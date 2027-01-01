package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.FlociLabels;
import io.floci.core.storage.StorageFactory;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Two Flocis on one Docker, {@code first} and {@code second}, each on a state directory of its own. */
class FlociOwnershipTest {

    @TempDir
    Path directory;

    private Path first;
    private Path second;
    private final Map<String, Map<String, String>> volumes = new TreeMap<>();
    private final Map<String, Map<String, String>> containers = new TreeMap<>();
    private final DockerClient docker = StateDirectories.docker(volumes);

    @BeforeEach
    void directoriesAndContainers() throws IOException {
        first = Files.createDirectory(directory.resolve("first"));
        second = Files.createDirectory(directory.resolve("second"));
        when(docker.listContainersCmd()).thenAnswer(ignored -> {
            ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
            Map<String, String> asked = new HashMap<>();
            when(list.withLabelFilter(anyMap())).thenAnswer(call -> {
                asked.putAll(call.getArgument(0));
                return list;
            });
            when(list.exec()).thenAnswer(call -> containers.entrySet().stream()
                    .filter(container -> container.getValue().entrySet().containsAll(asked.entrySet()))
                    .map(container -> container(container.getKey(), container.getValue())).toList());
            return list;
        });
    }

    @Test
    void whatThisFlociCreatedStaysItsOwnAfterAPortChange() {
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker));

        EmulatorConfig moved = StateDirectories.start(first, null, 4577, docker);

        assertTrue(FlociOwnership.owns(moved, created));
        assertTrue(FlociOwnership.owns(moved, FlociOwnership.labels(moved)));
        assertTrue(ContainerStorageHelper.volumeCreatedByThisFloci(moved, stored(moved, created)));
        assertTrue(ContainerStorageHelper.isAdoptable(moved, stored(moved, created), "eks"));
    }

    @Test
    void anotherFlocisIsNotThisOnesOnAnyOtherPort() {
        EmulatorConfig other = StateDirectories.start(second, null, 4577, docker);
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker));

        assertFalse(FlociOwnership.owns(other, created));
        assertFalse(ContainerStorageHelper.volumeCreatedByThisFloci(other, stored(other, created)));
        assertFalse(ContainerStorageHelper.isAdoptable(other, stored(other, created), "eks"));
    }

    @Test
    void whatNamesThisPortAloneIsThisFlocisAsBefore() {
        EmulatorConfig config = StateDirectories.start(first, "alpha", 4566, docker);

        assertTrue(FlociOwnership.owns(config, Map.of(ContainerStorageHelper.OWNER_LABEL, "alpha/4566")));
        assertTrue(FlociOwnership.owns(config, Map.of("floci_owner_port", "alpha/4566")));
        assertFalse(FlociOwnership.owns(config, Map.of(ContainerStorageHelper.OWNER_LABEL, "4566")));
        assertFalse(FlociOwnership.owns(config, Map.of(ContainerStorageHelper.OWNER_LABEL, "alpha/4577")));
        assertFalse(FlociOwnership.owns(config, Map.of()));
        assertFalse(FlociOwnership.owns(config, null));
    }

    @Test
    void anotherResourceNamespaceOnTheSameDirectoryIsAnotherFlocis() {
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, "alpha", 4566, docker));

        assertFalse(FlociOwnership.owns(StateDirectories.start(first, "beta", 4566, docker), created));
        assertFalse(FlociOwnership.owns(StateDirectories.start(first, null, 4566, docker), created));
    }

    @Test
    void anEarlierFlocisOnThisPortIsThisOnesOnceItsStateIsGone() {
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker));

        assertTrue(FlociOwnership.owns(StateDirectories.start(second, null, 4566, docker), created));
        assertTrue(FlociOwnership.owns(inMemory(4566), created));
    }

    // Catches: a start that removes, because it has no record of them, the instances and data of the Floci that had this
    // port before, which that one's state directory still names.
    @Test
    void whatNoRecordNamesIsLeftToTheStateDirectoryThatCreatedIt() {
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker));

        assertTrue(FlociOwnership.keptByAnotherState(StateDirectories.start(second, null, 4566, docker), created));
        assertTrue(FlociOwnership.keptByAnotherState(StateDirectories.startInMemory(second, 4566, docker), created));
        assertFalse(FlociOwnership.keptByAnotherState(StateDirectories.start(first, null, 4566, docker), created));
        assertFalse(FlociOwnership.keptByAnotherState(StateDirectories.start(first, null, 4577, docker), created));
    }

    @Test
    void onlyARunInMemoryKeepsWhatARecordOfAStateDirectoryNames() {
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker));
        EmulatorConfig inMemory = StateDirectories.startInMemory(first, 4566, docker);

        assertTrue(FlociOwnership.seededByState(inMemory, created));
        assertFalse(FlociOwnership.seededByState(inMemory, FlociOwnership.labels(inMemory)));
        assertFalse(FlociOwnership.seededByState(StateDirectories.start(first, null, 4566, docker), created));
        assertFalse(FlociOwnership.seededByState(StateDirectories.start(second, null, 4566, docker), created));
    }

    // Catches: a start on the same port that removes the instances of a Floci which has EC2's records alone in its state
    // directory; and one that leaves behind, as another directory's, what this one's own EC2 made or a user deletes.
    @Test
    void whatAServiceWithItsRecordsInTheDirectoryCreatesIsLeftToThatDirectory() {
        Map<String, String> ec2 = Map.of("ec2", "persistent");
        Map<String, String> created = made(StateDirectories.startMixed(first, 4566, "memory", ec2, docker), "ec2", "i-1");

        assertTrue(FlociOwnership.keptByAnotherState(StateDirectories.start(second, null, 4566, docker), created));
        assertTrue(FlociOwnership.keptByAnotherState(StateDirectories.startInMemory(second, 4566, docker), created));
        for (EmulatorConfig own : List.of(StateDirectories.startMixed(first, 4566, "memory", ec2, docker),
                StateDirectories.startMixed(first, 4577, "memory", ec2, docker),
                StateDirectories.start(first, null, 4566, docker))) {
            assertTrue(FlociOwnership.owns(own, created));
            assertFalse(FlociOwnership.keptByAnotherState(own, created));
            assertFalse(FlociOwnership.seededByState(own, created));
        }
    }

    // Catches: a leftover of a service in memory that stays for good because another service has its records in the
    // state directory.
    @ParameterizedTest
    @CsvSource({"memory, redshift, persistent, emr, j-1", "memory, ec2, persistent, redshift, warehouse",
            "memory, redshift, persistent, redshift, serverless_us-east-1_reports", "persistent, ec2, memory, ec2, i-1"})
    void whatAServiceInMemoryCreatesNamesNoStateDirectory(String mode, String other, String othersMode, String service,
                                                          String resource) {
        EmulatorConfig mixed = StateDirectories.startMixed(first, 4566, mode, Map.of(other, othersMode), docker);
        Map<String, String> created = made(mixed, service, resource);

        assertTrue(FlociOwnership.owns(mixed, created));
        assertFalse(created.containsKey(ContainerStorageHelper.STATE_LABEL));
        assertFalse(FlociOwnership.keptByAnotherState(mixed, created));
        assertFalse(FlociOwnership.seededByState(mixed, created));
        assertFalse(FlociOwnership.seededVolume(mixed, "volume", created));
    }

    // Catches: a run with a service in memory that removes what the service's records in this very directory name, or
    // starts something new on it.
    @ParameterizedTest
    @CsvSource({"memory, redshift, persistent, ec2, i-1", "memory, redshift, persistent, ec2-init, i-1",
            "memory, redshift, persistent, vpc-nat, nat-1", "memory, ec2, persistent, emr-serverless, 00f1",
            "memory, ec2, persistent, emr, j-1", "memory, ec2, persistent, eks, demo", "memory, ec2, persistent, , ",
            "memory, ec2, persistent, redshift, warehouse",
            "memory, redshift, persistent, redshift, serverless_us-east-1_reports", "persistent, ec2, memory, ec2, i-1",
            "persistent, redshift, memory, redshift, warehouse"})
    void whatAServicesRecordsInTheDirectoryNameStaysWhileItIsInMemory(String mode, String other, String othersMode,
                                                                      String service, String resource) {
        Map<String, String> created = made(StateDirectories.start(first, null, 4566, docker), service, resource);

        EmulatorConfig mixed = StateDirectories.startMixed(first, 4566, mode, Map.of(other, othersMode), docker);

        assertTrue(FlociOwnership.keptByAnotherState(mixed, created));
        assertTrue(FlociOwnership.ofAnotherState(mixed, created));
        assertTrue(FlociOwnership.seededByState(mixed, created));
        assertTrue(FlociOwnership.seededVolume(mixed, "volume", created));
        assertFalse(FlociOwnership.keptByAnotherState(StateDirectories.start(first, null, 4566, docker), created));
    }

    @Test
    void theLogSaysWhyAFlociLeavesAloneWhatItsOwnStateDirectoryKeeps() {
        Map<String, String> created = made(StateDirectories.start(first, null, 4566, docker), "ec2", "i-1");
        EmulatorConfig mixed = StateDirectories.startMixed(first, 4566, "persistent", Map.of("ec2", "memory"), docker);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(FlociOwnership.class,
                () -> assertTrue(FlociOwnership.keptByAnotherState(mixed, created))));

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("it is this Floci's own, but this run has the records of their service"
                + " in memory"), warnings.getFirst());
    }

    /** Records that a seed file named are kept in memory, those of a service with a mode of its own in the directory. */
    @Test
    void aRunOnSeedFilesRemovesTheVolumesOfAServiceWithItsRecordsInTheDirectory() {
        Map<String, String> history = new HashMap<>(unnamed(4566));
        history.put(ContainerStorageHelper.SERVICE_LABEL, "emr-serverless");
        volumes.put("history", history);
        EmulatorConfig config = StateDirectories.config(first, null, 4566);
        when(config.storage().memory().loadOnStart()).thenReturn(true);

        StateDirectories.startMixed(first, config, "memory", Map.of("ec2", "persistent"), docker);
        assertTrue(FlociOwnership.seededVolume(config, "history", history));

        StateDirectories.startMixed(first, config, "memory", Map.of("emrserverless", "persistent"), docker);
        assertFalse(FlociOwnership.seededVolume(config, "history", history));
    }

    /** An earlier version of Floci wrote no state directory on its volumes. */
    @Test
    void aRunOnSeedFilesKeepsTheVolumesThatStoodBeforeIt() {
        Map<String, String> unnamed = unnamed(4566);
        Map<String, String> others = unnamed(4577);
        volumes.put("standing", unnamed);
        volumes.put("floci-rds-0a1b2c", Map.of(FlociLabels.MANAGED, "true"));
        volumes.put("another-flocis", others);
        EmulatorConfig seeded = StateDirectories.startOnSeedFiles(first, 4566, docker);
        volumes.put("made", unnamed);

        assertTrue(FlociOwnership.seededVolume(seeded, "standing", unnamed));
        assertTrue(FlociOwnership.seededVolume(seeded, "floci-rds-0a1b2c", volumes.get("floci-rds-0a1b2c")));
        assertFalse(FlociOwnership.seededVolume(seeded, "made", unnamed));
        assertFalse(FlociOwnership.seededVolume(seeded, "another-flocis", others));
        assertFalse(FlociOwnership.seededVolume(seeded, "standing", Map.of()), "it is gone by now");
        assertFalse(FlociOwnership.seededVolume(StateDirectories.startInMemory(first, 4566, docker), "standing",
                unnamed));
        assertFalse(FlociOwnership.seededVolume(StateDirectories.start(first, null, 4566, docker), "standing",
                unnamed));
    }

    /** Without Docker's answer at the start, what stood then and what the run made can't be told apart. */
    @Test
    void aRunOnSeedFilesKeepsEveryVolumeWhereDockerDidNotAnswerAtItsStart() {
        Map<String, String> unnamed = unnamed(4566);
        DockerClient away = mock(DockerClient.class);
        when(away.listVolumesCmd()).thenThrow(new IllegalStateException("no Docker"));

        assertTrue(FlociOwnership.seededVolume(StateDirectories.startOnSeedFiles(first, 4566, away), "any", unnamed));
        assertFalse(FlociOwnership.seededVolume(StateDirectories.startInMemory(first, 4566, away), "any", unnamed));
    }

    @Test
    void aNameAStateDirectoryKeepsIsRefusedWithWhatFreesIt() {
        String rest = " it again, so remove it (docker rm x) only if that directory is gone. Set"
                + " floci.docker.resource-namespace so this Floci uses its own names";

        assertEquals(". A Floci started on the state directory with the ID 0a1b uses" + rest,
                FlociOwnership.usedAgain(Map.of(ContainerStorageHelper.STATE_LABEL, "team/0a1b"), "docker rm x"));
        assertEquals(". A Floci started on the state directory this one read its records from can use" + rest,
                FlociOwnership.usedAgain(Map.of(), "docker rm x"));
    }

    @Test
    void aLeftoverThatNamesNoStateDirectoryIsLeftToNoOther() {
        Map<String, String> inMemory = FlociOwnership.labels(inMemory(4566));
        EmulatorConfig own = StateDirectories.start(first, null, 4566, docker);

        assertFalse(FlociOwnership.keptByAnotherState(own, inMemory));
        assertFalse(FlociOwnership.keptByAnotherState(own, null));
    }

    @Test
    void theLogNamesEachOtherStateDirectoryOnce() {
        Map<String, String> one = FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker));
        Map<String, String> two = FlociOwnership.labels(StateDirectories.start(second, null, 4566, docker));
        EmulatorConfig third = StateDirectories.startInMemory(directory, 4566, docker);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(FlociOwnership.class, () -> {
            assertTrue(FlociOwnership.keptByAnotherState(third, one));
            assertTrue(FlociOwnership.keptByAnotherState(third, two));
            assertTrue(FlociOwnership.keptByAnotherState(third, one));
        }));

        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("--filter label=" + ContainerStorageHelper.STATE_LABEL + "="
                + one.get(ContainerStorageHelper.STATE_LABEL)), warnings.getFirst());
        assertTrue(warnings.getLast().contains(two.get(ContainerStorageHelper.STATE_LABEL)), warnings.getLast());
    }

    // A moved directory is not told from a copied one: its records name what it created, and the rest is left alone.
    @Test
    void aMovedStateDirectoryLeavesWhatItsRecordsDoNotName() throws IOException {
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker));

        EmulatorConfig moved = StateDirectories.start(Files.move(first, directory.resolve("moved")), null, 4566, docker);

        assertTrue(FlociOwnership.owns(moved, created));
        assertTrue(FlociOwnership.keptByAnotherState(moved, created));
    }

    @Test
    void aFlociThatMovedKeepsWhatItCreatedOnThePortAnotherOneHasNow() {
        EmulatorConfig other = StateDirectories.start(second, null, 4566, docker);
        EmulatorConfig memory = inMemory(4566);
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker));
        assertTrue(FlociOwnership.owns(other, created));

        // While the other one runs, which finds out without a start of its own.
        StateDirectories.start(first, null, 4577, docker);

        assertFalse(FlociOwnership.owns(other, created));
        assertFalse(FlociOwnership.owns(memory, created));
        assertFalse(ContainerStorageHelper.volumeCreatedByThisFloci(other, stored(other, created)));
        assertFalse(ContainerStorageHelper.isAdoptable(other, stored(other, created), "eks"));
    }

    @Test
    void whatAFlociCreatedOnItsLastPortIsTheNextOnesThereOnceItsStateIsGone() {
        StateDirectories.start(first, null, 4566, docker);
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, null, 4577, docker));

        assertTrue(FlociOwnership.owns(StateDirectories.start(second, null, 4577, docker), created));
    }

    @Test
    void nothingIsThisFlocisWhileDockerDoesNotSayWhetherItMoved() {
        Map<String, String> created = FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker));
        DockerClient failing = mock(DockerClient.class);
        when(failing.listVolumesCmd()).thenThrow(new DockerException("busy", 500));
        EmulatorConfig other = StateDirectories.start(second, null, 4566, failing);

        assertThrows(DockerException.class, () -> FlociOwnership.owns(other, created));
        assertTrue(FlociOwnership.owns(other, FlociOwnership.labels(other)));
    }

    @Test
    void aListingFindsWhatWasCreatedOnEveryPortOnceEach() {
        containers.put("old-port", with(FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker))));
        EmulatorConfig moved = StateDirectories.start(first, null, 4577, docker);
        containers.put("this-port", with(FlociOwnership.labels(moved)));
        containers.put("before-the-label", with(Map.of(ContainerStorageHelper.OWNER_LABEL, "4577")));
        containers.put("another", with(FlociOwnership.labels(StateDirectories.start(second, null, 4588, docker))));
        containers.put("another-service", FlociOwnership.labels(moved));

        List<String> found = FlociOwnership.listContainers(moved, docker,
                Map.of(ContainerStorageHelper.SERVICE_LABEL, "eks")).stream().map(Container::getId).sorted().toList();

        assertEquals(List.of("before-the-label", "old-port", "this-port"), found);
    }

    @Test
    void aSweepLeavesTheContainersOfAFlociThatMovedOffThisPort() {
        containers.put("moved", with(FlociOwnership.labels(StateDirectories.start(first, null, 4566, docker))));
        containers.put("leftover", with(Map.of(ContainerStorageHelper.OWNER_LABEL, "4566")));
        StateDirectories.start(first, null, 4577, docker);
        EmulatorConfig other = StateDirectories.start(second, null, 4566, docker);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.getDockerClient()).thenReturn(docker);

        assertTrue(new ContainerReconciler(lifecycle, other, Logger.getLogger(FlociOwnershipTest.class)).reconcile(
                FlociOwnership.filter(other, Map.of(ContainerStorageHelper.SERVICE_LABEL, "eks")), container -> true));

        verify(lifecycle).removeIfExistsStrict("leftover", true);
        verify(lifecycle, never()).removeIfExistsStrict(eq("moved"), anyBoolean());
    }

    /** The labels of what {@code service} creates for {@code resource}; without a service, as on a data volume. */
    private static Map<String, String> made(EmulatorConfig config, String service, String resource) {
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.defaultLabels(config));
        if (service != null) {
            labels.put(ContainerStorageHelper.SERVICE_LABEL, service);
            labels.put(ContainerStorageHelper.RESOURCE_ID_LABEL, resource);
        }
        labels.putAll(FlociOwnership.labels(config, labels));
        return labels;
    }

    private EmulatorConfig inMemory(int port) {
        EmulatorConfig config = StateDirectories.config(directory.resolve("memory"), null, port);
        when(config.storage().mode()).thenReturn("memory");
        new StateDirectoryId(config, mock(StorageFactory.class), docker).load();
        return config;
    }

    /** {@code owner} with the other labels a volume and a container of the EKS service carry. */
    private static Map<String, String> stored(EmulatorConfig config, Map<String, String> owner) {
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.putAll(with(owner));
        return labels;
    }

    /** The labels of a volume that a Floci on {@code port} created without a state directory. */
    private Map<String, String> unnamed(int port) {
        EmulatorConfig config = StateDirectories.startInMemory(directory, port, docker);
        return stored(config, FlociOwnership.labels(config));
    }

    private static Map<String, String> with(Map<String, String> owner) {
        Map<String, String> labels = new HashMap<>(owner);
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "eks");
        return labels;
    }

    private static Container container(String id, Map<String, String> labels) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(labels);
        return container;
    }
}
