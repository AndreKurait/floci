package io.floci.aws.services.ecr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ecr.model.ImageMetadata;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.RegistryHttpClient;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What the purge of a closed account deletes from the shared image registry, with the registry mocked. */
class EcrAccountPurgeTest {

    private static final String CLOSED = "111111111111";
    private static final String OPEN = "222222222222";
    private static final String REGION = "us-east-1";

    private final AccountAwareStorageBackend<Repository> repositories =
            new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
    private final AccountAwareStorageBackend<ImageMetadata> images =
            new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000");
    private EcrRegistryManager registry;
    private EcrService service;

    @BeforeEach
    void setUp() throws Exception {
        registry = mock(EcrRegistryManager.class);
        when(registry.internalRepoName(anyString(), anyString(), anyString())).thenAnswer(name ->
                name.getArgument(0) + "/" + name.getArgument(1) + "/" + name.getArgument(2));
        RegistryHttpClient http = mock(RegistryHttpClient.class);
        when(registry.httpClient()).thenReturn(http);
        when(http.catalogStrict()).thenReturn(List.of(storage(CLOSED, "app"), storage(CLOSED, "web"),
                storage(OPEN, "app")));
        when(registry.tryEnsureStarted()).thenReturn(true);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecr().enabled()).thenReturn(true);
        service = new EcrService(repositories, images, new InMemoryStorage<>(), registry, config,
                new RegionResolver(REGION, "000000000000"));
    }

    @Test
    void theAccountsImagesAreDeletedAndTheOtherAccountsStay() {
        when(registry.isStarted()).thenReturn(true);
        repository(CLOSED, "app");
        repository(CLOSED, "web");
        repository(OPEN, "app");
        IllegalStateException refused = new IllegalStateException("daemon down");
        doThrow(refused).doNothing().when(registry).deleteRepositoryStorageByInternalName(storage(CLOSED, "app"));

        assertThrows(AwsException.class, () -> service.purgeAccount(CLOSED));
        verify(registry).deleteRepositoryStorageByInternalName(storage(CLOSED, "web"));

        service.purgeAccount(CLOSED);
        verify(registry, times(2)).deleteRepositoryStorageByInternalName(storage(CLOSED, "app"));

        service.purgeAccount(CLOSED);
        verify(registry, times(2)).deleteRepositoryStorageByInternalName(storage(CLOSED, "app"));
        verify(registry, never()).deleteRepositoryStorageByInternalName(storage(OPEN, "app"));
        verify(registry, never()).pruneStorage();
    }

    @Test
    void theRegistryStorageGoesWithTheLastRepositories() {
        when(registry.isStarted()).thenReturn(true);
        repository(CLOSED, "app");
        doNothing().when(registry).pruneStorage();

        service.purgeAccount(OPEN);
        verify(registry, never()).pruneStorage();

        service.purgeAccount(CLOSED);
        verify(registry).pruneStorage();
    }

    @Test
    void aStoppedRegistryIsStartedOnlyForAnAccountThatPushedAnImage() {
        repository(CLOSED, "app");

        service.purgeAccount(CLOSED);
        verify(registry, never()).tryEnsureStarted();

        repository(OPEN, "app");
        images.putForAccount(OPEN, REGION + "::" + OPEN + "::app::sha256:1", new ImageMetadata());
        when(registry.tryEnsureStarted()).thenReturn(false);
        assertEquals("ServerException",
                assertThrows(AwsException.class, () -> service.purgeAccount(OPEN)).getErrorCode());
        verify(registry, never()).deleteRepositoryStorageByInternalName(any());

        when(registry.tryEnsureStarted()).thenReturn(true);
        service.purgeAccount(OPEN);
        verify(registry).deleteRepositoryStorageByInternalName(storage(OPEN, "app"));
    }

    private void repository(String account, String name) {
        Repository repository = new Repository();
        repository.setRepositoryName(name);
        repository.setRegistryId(account);
        repositories.putForAccount(account, REGION + "::" + account + "::" + name, repository);
    }

    private static String storage(String account, String name) {
        return account + "/" + REGION + "/" + name;
    }
}
