package io.floci.aws.services.cloudmap;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudmap.model.Namespace;
import io.floci.aws.services.cloudmap.model.Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * The tags of a namespace and of a service are authorization inputs IAM reads from the stored resource: a store that
 * refuses a tag write must leave the tags it reads unchanged.
 */
class CloudMapTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @Test
    void aRefusedNamespaceOrServiceTagWriteLeavesTheTagsIamReads() {
        AccountAwareStorageBackend<Namespace> namespaces = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        AccountAwareStorageBackend<Service> services = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        CloudMapService service = new CloudMapService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("cloudmap-namespaces.json", namespaces).withStore("cloudmap-services.json", services),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), new RegionResolver(REGION, ACCOUNT),
                JacksonConfig.jsonMapper(), null);
        String namespaceId = service.createHttpNamespace("guarded", null, null, tags(), REGION).getTargets()
                .get("NAMESPACE");
        String namespaceArn = service.getNamespace(namespaceId).getArn();
        String serviceArn = service.createService("guarded", namespaceId, null, null, null, null, null, null, tags(),
                REGION).getArn();
        for (String arn : List.of(namespaceArn, serviceArn)) {
            assertRefusedWritesLeaveTags(refusals(namespaces, services), tags -> service.tagResource(arn, tags),
                    keys -> service.untagResource(arn, keys), () -> service.storedTags(arn));
        }
    }
}
