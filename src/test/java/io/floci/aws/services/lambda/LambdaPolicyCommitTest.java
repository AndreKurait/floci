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

import java.nio.file.Path;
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
 * A function's resource policy is an authorization input: a refused store write must leave the policy IAM evaluates as
 * the one the store holds, and a write still being committed is not visible to a reader.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaPolicyCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String FUNCTION = "guarded";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final AtomicBoolean hold = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private LambdaService service;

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
                }
                if (refuse.get()) {
                    throw new IllegalStateException("the function store refused the write");
                }
                super.put(key, value);
            }
        };
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new LambdaService(new LambdaFunctionStore(functions), new WarmPool(),
                new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), null,
                new RegionResolver(REGION, ACCOUNT), storageFactory);
        service.createFunction(REGION, new HashMap<>(Map.of(
                "FunctionName", FUNCTION,
                "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "index.handler")));
        service.addPermission(REGION, FUNCTION, null, request("first"));
    }

    private static Map<String, Object> request(String statementId) {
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

    @Test
    void aRefusedAddPermissionLeavesThePolicyIamEvaluatesUnchanged() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.addPermission(REGION, FUNCTION, null, request("second")));

        assertEquals(List.of("first"), statementIds());
    }

    @Test
    void aRefusedRemovePermissionLeavesTheStatementInPlace() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.removePermission(REGION, FUNCTION, null, "first"));

        assertEquals(List.of("first"), statementIds());
    }

    @Test
    void aRefusedRestoreLeavesThePolicyIamEvaluatesUnchanged() {
        Map<String, Object> captured = new LinkedHashMap<>(service.policyStatements(ACCOUNT, REGION, FUNCTION).getFirst());
        captured.put("Action", "lambda:*");
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.restorePermissionStatement(REGION, FUNCTION, captured));

        assertEquals(List.of("first"), statementIds());
        assertEquals("lambda:InvokeFunction", service.policyStatements(ACCOUNT, REGION, FUNCTION).getFirst().get("Action"));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromThePolicyTheStoreHolds() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.addPermission(REGION, FUNCTION, null, request("second")));
        refuse.set(false);

        service.addPermission(REGION, FUNCTION, null, request("second"));
        service.removePermission(REGION, FUNCTION, null, "first");

        assertEquals(List.of("second"), statementIds());
    }

    @Test
    void aReaderWaitsForAWriteBeingCommittedAndThenSeesItWhole() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            hold.set(true);
            Future<?> write = pool.submit(() -> service.addPermission(REGION, FUNCTION, null, request("second")));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the policy write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<List<String>> read = pool.submit(() -> {
                thread.set(Thread.currentThread());
                return statementIds();
            });
            awaitBlockedOrDone(thread, read);
            assertFalse(read.isDone(), "a reader saw the policy while a write was still being committed");

            release.countDown();
            write.get(10, TimeUnit.SECONDS);
            assertEquals(List.of("first", "second"), read.get(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void aStatementListAReaderTookIsNotChangedByALaterWrite() {
        LambdaFunction taken = service.getFunction(REGION, FUNCTION);
        List<Map<String, Object>> before = taken.getPolicies();

        service.addPermission(REGION, FUNCTION, null, request("second"));

        assertEquals(1, before.size());
        assertEquals(2, service.getFunction(REGION, FUNCTION).getPolicies().size());
        assertThrows(UnsupportedOperationException.class, () -> service.getFunction(REGION, FUNCTION).getPolicies().clear());
    }
}
