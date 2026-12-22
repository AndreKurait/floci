package io.floci.aws.services.appsync;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.appsync.graphql.SchemaRegistry;
import io.floci.aws.services.appsync.graphql.auth.LambdaAuthorizerCache;
import io.floci.aws.services.appsync.model.GraphqlApi;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AppSyncTagCommitTest {
    private AccountAwareStorageBackend<GraphqlApi> apis;
    private AppSyncService service;
    private String arn;

    @BeforeEach
    void setUp() {
        apis = spy(AccountAwareStorageBackend.inMemory("000000000000"));
        service = AppSyncServiceFixture.create(Clock.systemUTC(), "http://localhost:4566", "us-east-1", null, apis, null,
                mock(SchemaRegistry.class), new LambdaAuthorizerCache());
        arn = service.createGraphqlApi(Map.of("name", "tagged", "authenticationType", "API_KEY"), "us-east-1").getArn();
        service.tagResource(arn, tags());
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        refuseWrites();

        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));

        assertEquals(tags(), service.getTags(arn));
    }

    @Test
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization() {
        refuseWrites();

        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")));

        assertEquals(tags(), service.getTags(arn));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredTags() {
        refuseWrites();
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev")));
        doCallRealMethod().when(apis).put(any(), any());

        service.untagResource(arn, List.of("owner"));

        assertEquals(Map.of("env", "prod"), service.getTags(arn));
    }

    private void refuseWrites() {
        doThrow(new IllegalStateException("the API store refused the write")).when(apis).put(any(), any());
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }
}
