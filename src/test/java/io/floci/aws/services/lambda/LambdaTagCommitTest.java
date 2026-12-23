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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private LambdaService service;
    private String functionArn;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, LambdaFunction> functions = new InMemoryStorage<>() {
            @Override
            public void put(String key, LambdaFunction value) {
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
        functionArn = service.createFunction(REGION, new HashMap<>(Map.of(
                "FunctionName", "tagged",
                "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Handler", "index.handler",
                "Tags", Map.of("env", "prod", "team", "blue")))).getFunctionArn();
    }

    @Test
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(functionArn, Map.of("env", "dev", "extra", "x")));

        assertEquals(Map.of("env", "prod", "team", "blue"), service.storedTags(functionArn));
        assertEquals(Map.of("env", "prod", "team", "blue"), service.listTags(functionArn));
    }

    @Test
    void aRefusedUntagLeavesTheTagInPlace() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.untagResource(functionArn, List.of("env", "team")));

        assertEquals(Map.of("env", "prod", "team", "blue"), service.storedTags(functionArn));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredTags() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagResource(functionArn, Map.of("env", "dev")));
        refuse.set(false);

        service.tagResource(functionArn, Map.of("owner", "ops"));
        service.untagResource(functionArn, List.of("team"));

        assertEquals(Map.of("env", "prod", "owner", "ops"), service.storedTags(functionArn));
    }
}
