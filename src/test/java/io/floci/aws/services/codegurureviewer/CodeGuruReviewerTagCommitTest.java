package io.floci.aws.services.codegurureviewer;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.codegurureviewer.model.RepositoryAssociation;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * The tags of a repository association are an authorization input IAM reads from the stored association: a store that
 * refuses a tag write must leave the tags it reads unchanged, and the tag writers take the one lock the association's
 * other writers take, so a failed store's restore never overwrites a committed change.
 */
class CodeGuruReviewerTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final JsonNode REPOSITORY = JacksonConfig.jsonMapper()
            .readTree("{\"CodeCommit\":{\"Name\":\"floci-service\"}}");

    private static CodeGuruReviewerService service(AccountAwareStorageBackend<RepositoryAssociation> store) {
        StorageFactory storageFactory = mock(StorageFactory.class);
        doReturn(store).when(storageFactory).create(anyString(), anyString(), any());
        return new CodeGuruReviewerService(storageFactory, new RegionResolver(REGION, ACCOUNT));
    }

    @Test
    void aRefusedTagOrUntagWriteLeavesTheTagsIamReads() {
        AccountAwareStorageBackend<RepositoryAssociation> store = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        CodeGuruReviewerService service = service(store);
        String arn = service.associateRepository(REPOSITORY, null, tags(), REGION).getAssociationArn();

        assertRefusedWritesLeaveTags(refusals(store), tags -> service.tagResource(REGION, arn, tags),
                keys -> service.untagResource(REGION, arn, keys), () -> service.storedTags(arn));
    }

    @Test
    void anUntagWaitsForATagWriteInFlight() throws Exception {
        ParkingStore<RepositoryAssociation> parking = new ParkingStore<>();
        CodeGuruReviewerService service = service(new AccountAwareStorageBackend<>(parking, null, ACCOUNT));
        String arn = service.associateRepository(REPOSITORY, null, tags(), REGION).getAssociationArn();
        parking.parkNextWrite();

        assertOperationWaitsForParkedStore(parking,
                () -> service.tagResource(REGION, arn, Map.of("env", "dev")),
                () -> service.untagResource(REGION, arn, List.of("owner")));

        assertEquals(Map.of("env", "dev"), service.storedTags(arn));
    }
}
