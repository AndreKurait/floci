package io.floci.aws.services.swf;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.swf.model.SwfDomain;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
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
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        service.registerDomain("tagged", "d", "7", tags, REGION);
        arn = service.domainArnFor(service.describeDomain(REGION, "tagged"), REGION);
        clearInvocations(domains);
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        refuseWrites();

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTagsForResource(arn));
    }

    @Test
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization() {
        refuseWrites();

        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTagsForResource(arn));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredTags() {
        refuseWrites();
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev")));
        doCallRealMethod().when(domains).put(any(), any());

        service.untagResource(arn, List.of("owner"));

        assertEquals(Map.of("env", "prod"), service.listTagsForResource(arn));
    }

    /** A tag write stores the domain under the key the domain lives at, not under its bare name. */
    @Test
    void tagAndUntagStoreTheDomainUnderItsOwnKey() {
        service.tagResource(arn, Map.of("extra", "x"));
        service.untagResource(arn, List.of("extra"));

        verify(domains, never()).put(eq("tagged"), any());
        verify(domains, times(2)).put(eq(REGION + ":tagged"), any());
    }

    private void refuseWrites() {
        doThrow(new IllegalStateException("the domain store refused the write")).when(domains).put(any(), any());
    }
}
