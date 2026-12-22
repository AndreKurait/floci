package io.floci.aws.services.lambda;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A policy reader looks the function up once before it takes the policy lock, which may migrate a legacy record and
 * so save it under the function's write lock. The lookup under the policy lock must leave the store as it is: a
 * save there would take the write lock while holding the policy lock, the reverse of the order every writer takes
 * them in.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaPolicyReadLockOrderTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String FUNCTION = "guarded";

    private LambdaFunctionStore store;
    private LambdaService service;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        store = spy(new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>()));
        service = new LambdaService(store, new WarmPool(), new CodeStore(Path.of("target/test-data/lambda-code")),
                new ZipExtractor(), null, new RegionResolver(REGION, ACCOUNT), storageFactory);
        service.createFunction(REGION, new HashMap<>(Map.of(
                "FunctionName", FUNCTION,
                "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "index.handler")));
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("StatementId", "first");
        request.put("Principal", "events.amazonaws.com");
        request.put("Action", "lambda:InvokeFunction");
        service.addPermission(REGION, FUNCTION, null, request);
    }

    @Test
    void policyStatementsLooksTheFunctionUpOnceBeforeTheLockAndReadsInPlaceUnderIt() {
        clearInvocations(store);

        List<Map<String, Object>> statements = service.policyStatements(ACCOUNT, REGION, FUNCTION);

        assertEquals(1, statements.size());
        verify(store, times(1)).getForAccount(eq(ACCOUNT), eq(REGION), eq(FUNCTION));
        verify(store, atLeastOnce()).getReadOnlyForAccount(eq(ACCOUNT), eq(REGION), eq(FUNCTION), eq("$LATEST"));
    }

    @Test
    void getPolicyLooksTheFunctionUpOnceBeforeTheLockAndReadsInPlaceUnderIt() {
        clearInvocations(store);

        Map<String, Object> policy = service.getPolicy(REGION, FUNCTION, null);

        assertEquals(1, ((List<?>) ((Map<?, ?>) policy.get("policy")).get("Statement")).size());
        verify(store, times(1)).get(eq(REGION), eq(FUNCTION));
        verify(store, atLeastOnce()).getReadOnlyForAccount(eq(ACCOUNT), eq(REGION), eq(FUNCTION), eq("$LATEST"));
    }
}
