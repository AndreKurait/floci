package io.floci.aws.services.ecr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What a repository's AWS KMS key is asked for where the repository cannot be stored, or the key is gone. */
class EcrRepositoryKeysTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String KEY = "arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555";
    private static final String ARN = "arn:aws:ecr:us-east-1:000000000000:repository/keyed";

    private final CallerKeyRequests requests = mock(CallerKeyRequests.class);
    private final KmsService kms = mock(KmsService.class);

    // Catches: a grant left on a key for a repository that was never stored.
    @Test
    void aRepositoryThatCannotBeStoredKeepsNoGrantOnItsKey() {
        when(requests.requireDataKey(anyList(), any(), eq(KEY), eq(ARN))).thenReturn(KEY);
        when(requests.make(anyString(), eq(KEY), eq(ARN), anyMap())).thenReturn(List.of("first", "second"));
        EcrService service = service(new InMemoryStorage<>() {
            @Override
            public void putAllAtomically(Map<String, Repository> values) {
                throw new IllegalStateException("storage unavailable");
            }
        });

        assertThrows(IllegalStateException.class, () ->
                service.createRepository("keyed", null, null, null, "KMS", KEY, null, REGION));

        verify(requests).retire(List.of("first"), KEY, ARN);
        verify(requests).retire(List.of("second"), KEY, ARN);
        assertEquals(List.of(), service.describeRepositories(null, null, REGION));
    }

    // Catches: a repository that can never be deleted because its key is gone, and one whose key is there deleted
    // without the permission to retire ECR's grants on it.
    @Test
    void aRepositoryWhoseKeyIsGoneIsDeletedWithoutAskingForTheKey() {
        when(requests.requireDataKey(anyList(), any(), eq(KEY), eq(ARN))).thenReturn(KEY);
        when(requests.make(anyString(), eq(KEY), eq(ARN), anyMap())).thenReturn(List.of("grant"));
        doThrow(new AwsException("AccessDeniedException", "not authorized", 403)).when(requests)
                .authorize(anyString(), any(), anyString(), anyString(), anyMap(), any());
        doThrow(new AwsException("NotFoundException", "no such key", 400)).when(requests)
                .retire(any(), anyString(), anyString());
        EcrService service = service(new InMemoryStorage<>());
        service.createRepository("keyed", null, null, null, "KMS", KEY, null, REGION);

        when(kms.findKeyArnOfAccount(KEY, ACCOUNT, REGION)).thenReturn(Optional.of(KEY));
        assertEquals("KmsException", assertThrows(AwsException.class, () ->
                service.deleteRepository("keyed", null, false, REGION)).getErrorCode());
        verify(requests, never()).retire(any(), anyString(), anyString());

        when(kms.findKeyArnOfAccount(KEY, ACCOUNT, REGION)).thenReturn(Optional.empty());
        service.deleteRepository("keyed", null, false, REGION);
        assertEquals(List.of(), service.describeRepositories(null, null, REGION));
    }

    private EcrService service(InMemoryStorage<String, Repository> repositories) {
        EcrRegistryManager registry = mock(EcrRegistryManager.class);
        when(registry.internalRepoName(anyString(), anyString(), anyString())).thenReturn("stored");
        EcrService service = new EcrService(repositories, new InMemoryStorage<>(), new InMemoryStorage<>(), registry,
                mock(EmulatorConfig.class), new RegionResolver(REGION, ACCOUNT));
        service.repositoryKeys = new EcrRepositoryKeys(requests, kms);
        return service;
    }
}
