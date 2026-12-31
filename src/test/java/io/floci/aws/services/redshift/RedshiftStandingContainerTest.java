package io.floci.aws.services.redshift;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The data of a cluster is in its container alone, which a Floci with another state directory may have made. */
class RedshiftStandingContainerTest {

    private static final String ACCOUNT = "111111111111";
    private static final String CONTAINER = "floci-aws-redshift-" + ACCOUNT + "-warehouse";
    private static final String OTHER_STATE = "0".repeat(32);

    @TempDir
    Path directory;

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final AccountAwareStorageBackend<Snapshot> snapshots = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<Cluster> clusters = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private DockerClient docker;
    private RedshiftService service;

    @BeforeEach
    void setUp() {
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.port()).thenReturn(4566);
        serviceOn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "redshift",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.STATE_LABEL, OTHER_STATE));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void serviceOn(Map<String, String> labels) {
        docker = SharedDaemon.holding(CONTAINER, labels);
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(any(), any(), any(TypeReference.class)))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        when(storage.create(any(), eq("redshift-snapshots.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) snapshots);
        when(storage.create(any(), eq("redshift-clusters.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) clusters);
        service = new RedshiftService(storage, new RedshiftContainerManager(mock(ContainerBuilder.class),
                SharedDaemon.lifecycleOn(docker), mock(ContainerLogStreamer.class), mock(ContainerDetector.class),
                mock(RedshiftDbIdentityProvisioner.class), config), config, new RegionResolver("us-east-1", ACCOUNT),
                mock(RedshiftProxyManager.class), mock(DockerHostResolver.class), new RedshiftCredentialBroker(), null,
                JacksonConfig.jsonMapper(), null, null, null, null, null, null, null, allowServiceCalls(), null, null,
                new ServiceConfigAccess(new ResolvedServiceCatalog(config), config));
    }

    @Test
    void aNewClusterTakesNoDatabaseThatAnotherStateDirectoryKeeps() {
        AwsRefusals.assertRefused("InternalFailure", 500, "Failed to start container: " + reason(),
                () -> service.createCluster("warehouse", "dc2.large", "admin", "Secret123"));

        assertStandsWithoutACluster();
    }

    @Test
    void aRestoredClusterTakesNoDatabaseThatAnotherStateDirectoryKeeps() {
        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotIdentifier("nightly");
        snapshot.setClusterIdentifier("source");
        snapshot.setMasterUsername("admin");
        snapshot.setMasterPassword("Secret123");
        snapshot.setStatus("available");
        snapshots.put("nightly", snapshot);

        AwsRefusals.assertRefused("InternalFailure", 500, "Failed to restore cluster from snapshot: " + reason(),
                () -> service.restoreFromClusterSnapshot("warehouse", "nightly"));

        assertStandsWithoutACluster();
    }

    private enum End {
        DELETE(service -> service.deleteCluster("warehouse")),
        CLOSED_ACCOUNT(service -> service.purgeAccount(ACCOUNT)),
        RESET(service -> {
            service.checkReset();
            service.beforeReset();
            service.afterReset();
        });

        private final Consumer<RedshiftService> call;

        End(Consumer<RedshiftService> call) {
            this.call = call;
        }
    }

    // Catches: a run in memory that ends a cluster it knows from a seed file and removes the only copy of its data,
    // which a Floci started on the state directory again has on record; and a new cluster that takes its place.
    @ParameterizedTest
    @EnumSource(End.class)
    void aRunInMemoryStopsAndKeepsTheDatabaseOfASeededCluster(End end) {
        startWithARecordedCluster("persistent", Optional.of("memory"));

        end.call.accept(service);

        assertEquals(List.of(), service.describeClusters(null));
        verify(docker).stopContainerCmd(SharedDaemon.HELD_ID);
        if (end == End.DELETE) {
            AwsRefusals.assertRefused("InternalFailure", 500, "Failed to start container: The name is taken by the"
                            + " container " + CONTAINER + ", which has the data of the state directory that Floci read"
                            + " its records from when it started. A Floci started on that directory uses it again, so"
                            + " remove it (docker rm -f -v " + CONTAINER + ") only to give up that data, or choose"
                            + " another name",
                    () -> service.createCluster("warehouse", "dc2.large", "admin", "Secret123"));
        }
        verify(docker, never()).removeContainerCmd(anyString());
    }

    // Catches: a container kept for good although Redshift itself stores that its cluster is gone.
    @ParameterizedTest
    @EnumSource(End.class)
    void aClusterThatRedshiftKeepsOnDiskTakesItsDatabaseWithIt(End end) {
        startWithARecordedCluster("memory", Optional.of("persistent"));

        end.call.accept(service);

        assertEquals(List.of(), service.describeClusters(null));
        verify(docker).removeContainerCmd(SharedDaemon.HELD_ID);
    }

    /** Its container is from before the state label, and the start does not take it over, as the cluster is paused. */
    private void startWithARecordedCluster(String mode, Optional<String> modeOfRedshift) {
        when(config.storage().mode()).thenReturn(mode);
        when(config.storage().services().redshift().mode()).thenReturn(modeOfRedshift);
        serviceOn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "redshift",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)));
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("warehouse");
        cluster.setClusterStatus("paused");
        clusters.put("warehouse", cluster);
        service.onStart(null);
    }

    private static String reason() {
        return "Stale container " + CONTAINER + ": name held by a container Floci did not create; it carries the owner"
                + " label 4566. A Floci started on the state directory with the ID " + OTHER_STATE + " uses it again,"
                + " so remove it (docker rm -f -v " + CONTAINER + ") only if that directory is gone. Set"
                + " floci.docker.resource-namespace so this Floci uses its own names";
    }

    private void assertStandsWithoutACluster() {
        verify(docker, never()).removeContainerCmd(anyString());
        verify(docker, never()).stopContainerCmd(anyString());
        assertEquals(List.of(), service.describeClusters(null));
    }
}
