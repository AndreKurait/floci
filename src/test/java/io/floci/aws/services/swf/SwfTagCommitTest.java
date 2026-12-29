package io.floci.aws.services.swf;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.swf.model.SwfDomain;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class SwfTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private AccountAwareStorageBackend<SwfDomain> domains;
    private SwfService service;
    private String arn;

    @BeforeEach
    void setUp() {
        domains = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new SwfService(new InMemoryStorageFactory(ACCOUNT).withStore("swf-domains.json", domains),
                new RegionResolver(REGION, ACCOUNT), Clock.systemUTC(), mock(LambdaInvoker.class));
        service.registerDomain("tagged", "d", "7", tags(), REGION);
        arn = service.domainArnFor(service.describeDomain(REGION, "tagged"), REGION);
        clearInvocations(domains);
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        assertRefusedWritesLeaveTags(refusals(domains), tags -> service.tagResource(arn, tags),
                keys -> service.untagResource(arn, keys), () -> service.listTagsForResource(arn));
    }

    /** A tag write stores the domain under the key the domain lives at, not under its bare name. */
    @Test
    void tagAndUntagStoreTheDomainUnderItsOwnKey() {
        service.tagResource(arn, Map.of("extra", "x"));
        service.untagResource(arn, List.of("extra"));

        verify(domains, never()).put(eq("tagged"), any());
        verify(domains, times(2)).put(eq(REGION + ":tagged"), any());
    }
}
