package io.floci.aws.services.connect;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.connect.model.ConnectInstance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class ConnectTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private AccountAwareStorageBackend<ConnectInstance> instances;
    private ConnectService service;
    private String arn;

    @BeforeEach
    void setUp() {
        instances = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new ConnectService(new InMemoryStorageFactory(ACCOUNT).withStore("connect-instances.json", instances),
                new RegionResolver(REGION, ACCOUNT), mock(IamService.class));
        arn = service.createInstance("CONNECT_MANAGED", "tagged", null, true, false, tags(), REGION).getArn();
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        assertRefusedWritesLeaveTags(refusals(instances), tags -> service.tagResource(REGION, arn, tags),
                keys -> service.untagResource(REGION, arn, keys), () -> service.listTags(REGION, arn));
    }
}
