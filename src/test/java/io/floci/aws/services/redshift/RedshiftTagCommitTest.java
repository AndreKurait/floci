package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The tags of a cluster are an authorization input IAM reads from the stored cluster: a store that refuses a tag write
 * must leave the tags it reads unchanged.
 */
class RedshiftTagCommitTest {
    private static final String ACCOUNT = "000000000000";

    @TempDir
    Path directory;

    private StorageFactory running;

    @AfterEach
    void shutdown() {
        if (running != null) {
            running.shutdownAll();
        }
    }

    @Test
    void aRefusedClusterTagWriteLeavesTheTagsIamReads() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode("redshift")).thenReturn("memory");
        StorageFactory factory = spy(new StorageFactory(config, access));
        running = factory;
        AccountAwareStorageBackend<Cluster> clusters = spy(factory.create("redshift", "redshift-clusters.json",
                new TypeReference<Map<String, Cluster>>() { }));
        doReturn(clusters).when(factory).create(eq("redshift"), eq("redshift-clusters.json"), any());
        RedshiftService service = new RedshiftService(factory, mock(RedshiftContainerManager.class), config,
                new RegionResolver("us-east-1", ACCOUNT), mock(RedshiftProxyManager.class),
                mock(DockerHostResolver.class), new RedshiftCredentialBroker(),
                allowServiceCalls());
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("warehouse");
        cluster.setNodeType("dc2.large");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123!");
        cluster.setClusterStatus("available");
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        cluster.setTags(tags);
        clusters.putForAccount(ACCOUNT, "warehouse", cluster);
        String arn = service.clusterArn("warehouse");
        assertEquals(tags, service.listTagsForResource(arn));
        doThrow(new IllegalStateException("the store refused the write")).when(clusters).put(any(), any());

        assertThrows(IllegalStateException.class, () -> service.createTags(arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(tags, service.listTagsForResource(arn));
        assertThrows(IllegalStateException.class, () -> service.deleteTags(arn, List.of("owner", "env")));
        assertEquals(tags, service.listTagsForResource(arn));

        doCallRealMethod().when(clusters).put(any(), any());
        service.deleteTags(arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.listTagsForResource(arn));
    }
}
