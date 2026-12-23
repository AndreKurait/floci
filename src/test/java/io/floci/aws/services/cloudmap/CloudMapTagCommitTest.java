package io.floci.aws.services.cloudmap;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudmap.model.Namespace;
import io.floci.aws.services.cloudmap.model.Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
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
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        String namespaceId = service.createHttpNamespace("guarded", null, null, tags, REGION).getTargets()
                .get("NAMESPACE");
        String namespaceArn = service.getNamespace(namespaceId).getArn();
        String serviceArn = service.createService("guarded", namespaceId, null, null, null, null, null, null, tags,
                REGION).getArn();
        doThrow(new IllegalStateException("the store refused the write")).when(namespaces).put(any(), any());
        doThrow(new IllegalStateException("the store refused the write")).when(services).put(any(), any());

        for (String arn : List.of(namespaceArn, serviceArn)) {
            assertThrows(IllegalStateException.class,
                    () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")), arn);
            assertEquals(tags, service.storedTags(arn), arn);
            assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")), arn);
            assertEquals(tags, service.storedTags(arn), arn);
        }

        doCallRealMethod().when(namespaces).put(any(), any());
        service.untagResource(namespaceArn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.storedTags(namespaceArn));
    }
}
