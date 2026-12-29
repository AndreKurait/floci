package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.MskConfiguration;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Mockito;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The tags of a cluster are an authorization input IAM reads from the stored cluster: a store that refuses a tag write
 * must leave the tags it reads unchanged, and every writer of a stored cluster or configuration takes the lock the tag
 * writers take, so a failed store's restore never overwrites a committed change.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class MskTagCommitTest {
    private static final String ACCOUNT = "000000000000";

    private AccountAwareStorageBackend<MskCluster> clusters;
    private AccountAwareStorageBackend<MskConfiguration> configurations;
    private MskService service;

    private void service(AccountAwareStorageBackend<MskCluster> clusterStore,
                         AccountAwareStorageBackend<MskConfiguration> configurationStore) {
        clusters = clusterStore;
        configurations = configurationStore;
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenAnswer(invocation -> "msk-configurations.json".equals(invocation.getArgument(1))
                        ? configurationStore : clusterStore);
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MskServiceConfig msk = Mockito.mock(EmulatorConfig.MskServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.msk()).thenReturn(msk);
        when(msk.mock()).thenReturn(true);
        when(msk.configurationTags()).thenReturn(true);
        when(config.defaultRegion()).thenReturn("us-east-1");
        RegionResolver regions = Mockito.mock(RegionResolver.class);
        when(regions.getRegion()).thenReturn("us-east-1");
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(regions.getDefaultRegion()).thenReturn("us-east-1");
        service = new MskService(storageFactory, config, regions, Mockito.mock(RedpandaManager.class),
                Mockito.mock(MskBrokerAddresses.class), Mockito.mock(MskClusterKeys.class));
    }

    @Test
    void aRefusedClusterTagOrUntagWriteLeavesTheTagsIamReads() {
        service(spy(AccountAwareStorageBackend.inMemory(ACCOUNT)), AccountAwareStorageBackend.inMemory(ACCOUNT));
        String arn = service.createCluster("guarded").getClusterArn();
        service.tagResource(arn, tags());
        doThrow(new IllegalStateException("the cluster store refused the write")).when(clusters).put(any(), any());

        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(tags(), service.storedTags(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")));
        assertEquals(tags(), service.storedTags(arn));

        doCallRealMethod().when(clusters).put(any(), any());
        service.untagResource(arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.storedTags(arn));
    }

    @Test
    void aRefusedConfigurationTagWriteLeavesItsTags() {
        service(AccountAwareStorageBackend.inMemory(ACCOUNT), spy(AccountAwareStorageBackend.inMemory(ACCOUNT)));
        String arn = service.createConfiguration("guarded", "d", List.of("3.6.0"), "auto.create.topics.enable=true")
                .getArn();
        service.tagResource(arn, tags());
        doThrow(new IllegalStateException("the configuration store refused the write")).when(configurations)
                .put(any(), any());

        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev")));
        assertEquals(tags(), service.listTagsForResource(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner")));
        assertEquals(tags(), service.listTagsForResource(arn));
    }

    @Test
    void anUntagAndADeleteWaitForAClusterTagWriteInFlight() throws Exception {
        ParkingStore<MskCluster> parking = new ParkingStore<>();
        service(new AccountAwareStorageBackend<>(parking, null, ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT));
        String arn = service.createCluster("guarded").getClusterArn();
        service.tagResource(arn, tags());
        parking.parkNextWrite();

        assertOperationWaitsForParkedStore(parking,
                () -> service.tagResource(arn, Map.of("env", "dev")),
                () -> service.untagResource(arn, List.of("owner")));

        assertEquals(Map.of("env", "dev"), service.storedTags(arn));
    }

    @Test
    void aClusterDeleteWaitsForAClusterTagWriteInFlight() throws Exception {
        ParkingStore<MskCluster> parking = new ParkingStore<>();
        service(new AccountAwareStorageBackend<>(parking, null, ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT));
        String arn = service.createCluster("guarded").getClusterArn();
        parking.parkNextWrite();

        assertOperationWaitsForParkedStore(parking,
                () -> service.tagResource(arn, Map.of("env", "dev")),
                () -> service.deleteCluster(arn));

        assertEquals(Map.of(), service.storedTags(arn));
    }

    @Test
    void aConfigurationUpdateWaitsForAConfigurationTagWriteInFlight() throws Exception {
        ParkingStore<MskConfiguration> parking = new ParkingStore<>();
        service(AccountAwareStorageBackend.inMemory(ACCOUNT), new AccountAwareStorageBackend<>(parking, null, ACCOUNT));
        String arn = service.createConfiguration("guarded", "d", List.of("3.6.0"), "auto.create.topics.enable=true")
                .getArn();
        service.tagResource(arn, tags());
        parking.parkNextWrite();

        assertOperationWaitsForParkedStore(parking,
                () -> service.tagResource(arn, Map.of("env", "dev")),
                () -> service.updateConfiguration(arn, "described", "auto.create.topics.enable=false"));

        assertEquals(Map.of("owner", "platform", "env", "dev"), service.listTagsForResource(arn));
        assertEquals(2, service.describeConfiguration(arn).getLatestRevision().getRevision());
        assertEquals("described", service.describeConfiguration(arn).getLatestRevision().getDescription());
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }
}
