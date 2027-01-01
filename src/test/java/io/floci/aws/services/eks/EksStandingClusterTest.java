package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.eks.model.CertificateAuthority;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A cluster's node and data volume have the name the user chose. A new cluster takes neither from another state
 * directory on the same port: its node would start on the data of that directory's cluster.
 */
class EksStandingClusterTest {

    private static final String NAME = "floci-aws-eks-demo";
    private static final String OTHER_STATE = "0".repeat(32);
    private static final String REST = ". A Floci started on the state directory with the ID " + OTHER_STATE
            + " uses it again, so remove it (%s) only if that directory is gone. Set floci.docker.resource-namespace"
            + " so this Floci uses its own names";

    @TempDir
    Path directory;

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final Cluster cluster = new Cluster();
    private EmulatorConfig config;

    @BeforeEach
    void setUp() {
        configure(StateDirectories.start(directory, null, 4566, StateDirectories.docker(new HashMap<>())));
        when(containerBuilder.newContainer(anyString())).thenThrow(new IllegalStateException("the name is free"));
        cluster.setName("demo");
    }

    private void configure(EmulatorConfig started) {
        config = started;
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services().eks().defaultImage()).thenReturn("rancher/k3s:v1.36.0-k3s1");
        when(config.services().eks().imageTemplate()).thenReturn(Optional.empty());
    }

    /** A cluster created while no Docker answered is on record without a node, and gets its first one at a restore. */
    @ParameterizedTest
    @CsvSource({"false, another-container", "true, another-container", "true, " + NAME})
    void aClusterWithoutANodeTakesNoVolumeThatAnotherStateDirectoryKeeps(boolean onRecord, String standing) {
        DockerClient docker = SharedDaemon.holding(standing, labels(OTHER_STATE));
        addVolume(docker, labels(OTHER_STATE));

        assertEquals("The volume " + NAME + " has the data of another cluster" + REST.formatted("docker rm -f -v "
                + NAME + "; docker volume rm " + NAME), onRecord ? restoreFailure(docker) : refusal(docker));
        assertNothingRemoved(docker);
    }

    // Catches: a new cluster with EKS in memory that starts on the data of one which EKS's records in the same directory
    // name.
    @Test
    void aNewClusterInMemoryTakesNoVolumeOfARecordInTheDirectory() {
        DockerClient docker = SharedDaemon.holding("another-container", Map.of());
        addVolume(docker, labels(null));
        configure(StateDirectories.startMixed(directory, 4566, "memory", Map.of("ec2", "persistent"),
                StateDirectories.docker(new HashMap<>())));

        assertTrue(refusal(docker).startsWith("The volume " + NAME + " has the data of another cluster"));
        assertNothingRemoved(docker);
    }

    /** One created while no Docker answered may be on record as ACTIVE, without certificate data. */
    @Test
    void anActiveClusterWithoutCertificateDataTakesNoVolumeThatAnotherStateDirectoryKeeps() {
        DockerClient docker = SharedDaemon.holding("another-container", Map.of());
        addVolume(docker, labels(OTHER_STATE));
        cluster.setStatus(ClusterStatus.ACTIVE);
        cluster.setFinalizePending(true);

        assertEquals("The volume " + NAME + " has the data of another cluster" + REST.formatted("docker rm -f -v "
                + NAME + "; docker volume rm " + NAME), assertThrows(IllegalStateException.class,
                () -> manager(docker).restoreCluster(cluster)).getMessage());
        assertNothingRemoved(docker);
    }

    // Catches: a cluster of a copied or moved state directory that no longer comes back on its own data.
    @Test
    void aClusterThatWasReadyIsRestoredOnItsVolumeWhateverDirectoryMadeIt() {
        DockerClient docker = SharedDaemon.holding("another-container", Map.of());
        addVolume(docker, labels(OTHER_STATE));
        cluster.setCertificateAuthority(new CertificateAuthority("ca-data"));

        assertEquals("the name is free", restoreFailure(docker));
    }

    // Catches: a node that exits before it was ready and is made again after the other directory's data is deleted.
    @Test
    void freshDataForANodeDeletesNoVolumeThatAnotherStateDirectoryKeeps() {
        DockerClient docker = SharedDaemon.holding("another-container", Map.of());
        EksClusterManager manager = manager(docker);
        cluster.setDockerName(NAME);
        Map<String, String> made = new HashMap<>(manager.dataVolumeIdentity(cluster));
        made.put(ContainerStorageHelper.STATE_LABEL, OTHER_STATE);
        addVolume(docker, made);

        assertEquals("Volume " + NAME + " belongs to another state directory; it is kept", assertThrows(
                IllegalStateException.class, () -> manager.removeClusterDataVolume(cluster)).getMessage());
        assertNothingRemoved(docker);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aClusterWithoutANodeTakesNoNodeThatAnotherStateDirectoryKeeps(boolean onRecord) {
        DockerClient docker = SharedDaemon.holding(NAME, labels(OTHER_STATE));

        assertTrue((onRecord ? restoreFailure(docker) : refusal(docker)).endsWith(REST.formatted("docker rm -f -v " + NAME)));
        assertNothingRemoved(docker);
    }

    // Catches: a volume taken because Docker did not say whose it is.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aClusterWithoutANodeTakesNoVolumeWhoseLabelsDockerDoesNotTell(boolean onRecord) {
        DockerClient docker = SharedDaemon.holding(NAME, labels(null));
        when(docker.inspectVolumeCmd(NAME)).thenThrow(new InternalServerErrorException("busy"));

        assertEquals("Could not read the labels of volume " + NAME + "; it is kept",
                onRecord ? restoreFailure(docker) : refusal(docker));
        assertNothingRemoved(docker);
    }

    // Catches: a create that refuses the node or the volume that a deleted cluster of this directory has left.
    @Test
    void aNewClusterTakesWhatThisStateDirectoryLeft() {
        DockerClient docker = SharedDaemon.holding(NAME, labels(null));
        addVolume(docker, labels(null));

        assertEquals("the name is free", refusal(docker));
        verify(docker).removeContainerCmd(SharedDaemon.HELD_ID);
    }

    /** The volume of a cluster that a seed file named, created by an earlier version of Floci, stays at its delete. */
    @Test
    void aRunOnSeedFilesStartsNoNewClusterOnAVolumeThatStoodBefore() {
        Map<String, String> before = labels(null);
        before.remove(ContainerStorageHelper.STATE_LABEL);
        before.putAll(FlociLabels.defaultLabels("aws", ""));
        configure(StateDirectories.startOnSeedFiles(directory, 4566, StateDirectories.docker(Map.of(NAME, before))));
        DockerClient docker = SharedDaemon.holding("another-container", Map.of());
        addVolume(docker, before);

        assertEquals("The volume " + NAME + " has the data of another cluster. A Floci started on the state directory"
                + " this one read its records from can use it again, so remove it (docker rm -f -v " + NAME
                + "; docker volume rm " + NAME + ") only if that directory is gone. Set floci.docker.resource-namespace"
                + " so this Floci uses its own names", refusal(docker));
        assertNothingRemoved(docker);
    }

    /** As for the label: a cluster on record that was never ready, whose node a run on seed files makes again. */
    @Test
    void freshDataForANodeDeletesNoVolumeThatStoodBeforeARunOnSeedFiles() {
        DockerClient docker = SharedDaemon.holding("another-container", Map.of());
        cluster.setDockerName(NAME);
        Map<String, String> before = new HashMap<>(manager(docker).dataVolumeIdentity(cluster));
        before.putAll(FlociLabels.defaultLabels("aws", ""));
        before.remove(ContainerStorageHelper.STATE_LABEL);
        configure(StateDirectories.startOnSeedFiles(directory, 4566, StateDirectories.docker(Map.of(NAME, before))));
        addVolume(docker, before);

        assertEquals("Volume " + NAME + " belongs to another state directory; it is kept", assertThrows(
                IllegalStateException.class, () -> manager(docker).removeClusterDataVolume(cluster)).getMessage());
        assertNothingRemoved(docker);
    }

    private EksClusterManager manager(DockerClient docker) {
        return EksClusterManagers.create(containerBuilder, SharedDaemon.lifecycleOn(docker),
                mock(ContainerDetector.class), mock(PortAllocator.class), mock(DockerHostResolver.class),
                mock(EcrRegistryManager.class), config, mock(RegionResolver.class));
    }

    private String restoreFailure(DockerClient docker) {
        cluster.setStatus(ClusterStatus.CREATING);
        return assertThrows(IllegalStateException.class, () -> manager(docker).restoreCluster(cluster)).getMessage();
    }

    private String refusal(DockerClient docker) {
        EksClusterManager manager = manager(docker);
        String message = assertThrows(IllegalStateException.class, () -> manager.tryStartCluster(cluster)).getMessage();
        // The failed cluster's delete, which has no node to remove.
        manager.stopCluster(cluster);
        return message;
    }

    private void assertNothingRemoved(DockerClient docker) {
        verify(docker, never()).removeContainerCmd(anyString());
        verify(docker, never()).stopContainerCmd(anyString());
        verify(docker, never()).removeVolumeCmd(anyString());
        verify(docker, never()).createContainerCmd(anyString());
        verify(docker, never()).startContainerCmd(anyString());
        verify(docker, never()).execCreateCmd(anyString());
    }

    /** This Floci's labels, with {@code state} for its own state directory's, if any is given. */
    private Map<String, String> labels(String state) {
        Map<String, String> labels = new HashMap<>(FlociOwnership.labels(config));
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "eks");
        assertTrue(labels.containsKey(ContainerStorageHelper.STATE_LABEL));
        if (state != null) {
            labels.put(ContainerStorageHelper.STATE_LABEL, state);
        }
        return labels;
    }

    private static void addVolume(DockerClient docker, Map<String, String> labels) {
        InspectVolumeCmd look = mock(InspectVolumeCmd.class);
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(NAME);
        when(volume.getLabels()).thenReturn(labels);
        when(look.exec()).thenReturn(volume);
        when(docker.inspectVolumeCmd(NAME)).thenReturn(look);
    }
}
