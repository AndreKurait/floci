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
import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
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
        assertRefusedWritesLeaveTags(refusals(apis), tags -> service.tagResource(arn, tags),
                keys -> service.untagResource(arn, keys), () -> service.getTags(arn));
    }
}
