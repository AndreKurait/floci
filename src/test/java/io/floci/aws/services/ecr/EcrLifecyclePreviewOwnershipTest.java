package io.floci.aws.services.ecr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ecr.model.ImageMetadata;
import io.floci.aws.services.ecr.model.Repository;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.floci.aws.services.ecr.EcrLifecyclePreviewSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EcrLifecyclePreviewOwnershipTest {

    @Test
    @SuppressWarnings("unchecked")
    void actualCallerPartitionCannotReadOrMigrateDefaultLegacyOrForeignInnerRows() throws Exception {
        String other = "111111111111";
        InMemoryStorage<String, Repository> rows = new InMemoryStorage<>();
        InMemoryStorage<String, ImageMetadata> images = new InMemoryStorage<>();
        try (EcrLifecyclePreviewSupport owner = new EcrLifecyclePreviewSupport(rows, images)) {
            Repository legacy = new Repository(owner.create());
            legacy.setRepositoryGeneration(null);
            rows.put(KEY, legacy);
            rows.delete(ACCOUNT + "/" + KEY);
            RequestContext request = new RequestContext();
            request.setAccountId(other);
            Instance<RequestContext> context = mock(Instance.class);
            when(context.get()).thenReturn(request);
            AccountAwareStorageBackend<Repository> repositories = new AccountAwareStorageBackend<>(rows, context, ACCOUNT);
            AccountAwareStorageBackend<ImageMetadata> metadata = new AccountAwareStorageBackend<>(images, context, ACCOUNT);
            EcrService caller = new EcrService(repositories, metadata, new InMemoryStorage<>(), owner.manager,
                    mock(EmulatorConfig.class), new RegionResolver(REGION, ACCOUNT));
            Set<String> before = Set.copyOf(rows.keys());
            assertTrue(caller.storedTags(arn(REGION, other)).isEmpty());
            assertEquals("RepositoryNotFoundException", assertThrows(AwsException.class,
                    () -> caller.getLifecyclePolicyPreview(NAME, null, List.of(), null, null, null, REGION)).getErrorCode());
            assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                    () -> caller.startLifecyclePolicyPreview(NAME, ACCOUNT, countPolicy(), REGION)).getErrorCode());
            assertEquals(before, rows.keys());
            assertSame(legacy, rows.get(KEY).orElseThrow());
            String logical = REGION + "::" + other + "::" + NAME;
            rows.put(other + "/" + logical, new Repository(legacy));
            assertTrue(caller.storedTags(arn(REGION, other)).isEmpty());
            Repository valid = new Repository(legacy);
            valid.setRegistryId(other);
            valid.setRepositoryArn(arn(REGION, other));
            valid.setRepositoryGeneration(UUID.randomUUID().toString());
            valid.setTags(Map.of("team", "other-account"));
            rows.put(other + "/" + logical, valid);
            assertEquals(Map.of("team", "other-account"), caller.storedTags(arn(REGION, other)));
            caller.startLifecyclePolicyPreview(NAME, null, countPolicy(), REGION);
            assertNotNull(rows.get(other + "/" + logical).orElseThrow().getLifecyclePolicyPreview());
            assertNull(legacy.getLifecyclePolicyPreview());
            assertNull(legacy.getRepositoryGeneration());
            assertSame(legacy, rows.get(KEY).orElseThrow());
            assertTrue(caller.storedTags(arn("us-west-2", other)).isEmpty());
        }
    }

    private static String arn(String region, String account) {
        return AwsArnUtils.Arn.of("ecr", region, account, "repository/" + NAME).toString();
    }
}
