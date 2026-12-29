package io.floci.aws.services.lambda;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final RefusingStore<LambdaFunction> functions = new RefusingStore<>();
    private LambdaService service;
    private String functionArn;

    @BeforeEach
    void setUp() {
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
                "Tags", tags()))).getFunctionArn();
    }

    @Test
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds() {
        assertRefusedWritesLeaveTags(functions::refuse, tags -> service.tagResource(functionArn, tags),
                keys -> service.untagResource(functionArn, keys), () -> service.storedTags(functionArn),
                () -> service.listTags(functionArn));
    }
}
