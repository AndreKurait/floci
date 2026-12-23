package io.floci.aws.services.emr;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.emr.EmrServiceFixture.ACCOUNT;
import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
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
        service.addTags(created.getId(), Map.of("owner", "platform", "env", "prod"));
        Map<String, String> tags = Map.of("owner", "platform", "env", "prod");
        assertEquals(tags, service.storedTags(arn));
        doThrow(new IllegalStateException("the cluster store refused the write")).when(clusters).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> service.addTags(created.getId(), Map.of("env", "dev", "extra", "x")));
        assertEquals(tags, service.storedTags(arn));
        assertThrows(IllegalStateException.class, () -> service.removeTags(created.getId(), List.of("owner", "env")));
        assertEquals(tags, service.storedTags(arn));

        doCallRealMethod().when(clusters).put(any(), any());
        service.removeTags(created.getId(), List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.storedTags(arn));
    }
}
