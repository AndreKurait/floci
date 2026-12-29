package io.floci.aws.services.emr;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.emr.EmrServiceFixture.ACCOUNT;
import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.mockito.Mockito.spy;

/**
 * The tags of a cluster are an authorization input IAM reads from the stored cluster: a store that refuses a tag write
 * must leave the tags it reads unchanged.
 */
class EmrTagCommitTest {

    @Test
    void aRefusedClusterTagOrUntagWriteLeavesTheTagsIamReads() {
        AccountAwareStorageBackend<EmrCluster> clusters = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        EmrService service = EmrServiceFixture.on(
                new InMemoryStorageFactory(ACCOUNT).withStore("emr-clusters.json", clusters)).service;
        EmrCluster created = service.runJobFlow(cluster("guarded", true), REGION);
        String arn = created.getClusterArn();
        service.addTags(created.getId(), tags());

        assertRefusedWritesLeaveTags(refusals(clusters), tags -> service.addTags(created.getId(), tags),
                keys -> service.removeTags(created.getId(), keys), () -> service.storedTags(arn));
    }
}
