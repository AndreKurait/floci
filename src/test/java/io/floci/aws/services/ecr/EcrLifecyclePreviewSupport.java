package io.floci.aws.services.ecr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.ecr.model.Image;
import io.floci.aws.services.ecr.model.ImageMetadata;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.core.storage.StorageBatch;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

final class EcrLifecyclePreviewSupport implements AutoCloseable {

    static final String ACCOUNT = "000000000000";
    static final String REGION = "us-east-1";
    static final String NAME = "preview-unit";
    static final String KEY = REGION + "::" + ACCOUNT + "::" + NAME;
    static final String PHYSICAL = ACCOUNT + "/" + REGION + "/" + NAME;
    static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    final EcrLifecyclePreviewRegistry registry;
    final EcrRegistryManager manager;
    final AccountAwareStorageBackend<Repository> repositories;
    final AccountAwareStorageBackend<ImageMetadata> metadata;
    final EcrService service;

    EcrLifecyclePreviewSupport(StorageBackend<String, Repository> rawRepositories,
                              StorageBackend<String, ImageMetadata> rawMetadata) throws Exception {
        registry = new EcrLifecyclePreviewRegistry();
        manager = mock(EcrRegistryManager.class);
        registry.runFor(manager);
        repositories = new AccountAwareStorageBackend<>(rawRepositories, null, ACCOUNT);
        metadata = new AccountAwareStorageBackend<>(rawMetadata, null, ACCOUNT);
        service = new EcrService(repositories, metadata, new InMemoryStorage<>(), manager,
                mock(EmulatorConfig.class), new RegionResolver(REGION, ACCOUNT));
    }

    Repository create() {
        return service.createRepository(NAME, null, null, null, null, null, Map.of("team", "blue", "empty", ""), REGION);
    }

    EcrLifecyclePreviews.View start(String policy) {
        return service.startLifecyclePolicyPreview(NAME, null, policy, REGION);
    }

    EcrLifecyclePreviews.View get() {
        return service.getLifecyclePolicyPreview(NAME, null, List.of(), null, null, null, REGION);
    }

    String manifest(String label) throws Exception {
        EcrLifecyclePreviewRegistry.Contents image = EcrLifecyclePreviewRegistry.contents(label);
        registry.seedBlob(PHYSICAL, image.config());
        registry.seedBlob(PHYSICAL, image.layer());
        return image.manifest();
    }

    Image push(String label, String tag) throws Exception {
        return service.putImage(NAME, manifest(label), EcrLifecyclePreviewRegistry.OCI, tag, null, null, REGION);
    }

    static String digest(String manifest) {
        return EcrLifecyclePreviewRegistry.digest(manifest.getBytes(StandardCharsets.UTF_8));
    }

    static String countPolicy() throws Exception {
        return EcrLifecyclePreviewIntegrationTest.policy("any", null, null, "imageCountMoreThan", 1);
    }

    static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "Bounded fixture interleaving did not arrive");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Override
    public void close() {
        registry.close();
    }

    static final class FaultStore<T> extends InMemoryStorage<String, T> {
        boolean failPut;
        boolean failDelete;

        @Override
        public synchronized void apply(StorageBatch<String, T> batch) {
            if (failPut && !batch.puts().isEmpty()) {
                throw new IllegalStateException("Injected atomic put refusal");
            }
            if (failDelete && !batch.deletes().isEmpty()) {
                throw new IllegalStateException("Injected atomic delete refusal");
            }
            super.apply(batch);
        }

        @Override
        public synchronized void putAllAtomically(Map<String, T> entries) {
            if (failPut) {
                throw new IllegalStateException("Injected atomic put refusal");
            }
            super.putAllAtomically(entries);
        }

        @Override
        public synchronized void deleteAllAtomically(Set<String> keys) {
            if (failDelete) {
                throw new IllegalStateException("Injected atomic delete refusal");
            }
            super.deleteAllAtomically(keys);
        }
    }
}
