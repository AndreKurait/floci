package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.DockerException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StateDirectoryIdTest {

    @TempDir
    Path directory;

    private final Map<String, Map<String, String>> volumes = new TreeMap<>();
    private final DockerClient docker = StateDirectories.docker(volumes);

    @Test
    void aDirectoryKeepsItsIdOnEveryPort() {
        String id = id(StateDirectories.start(directory, null, 4566, docker));

        assertTrue(id.matches("[0-9a-f]{32}"), id);
        assertEquals(id, id(StateDirectories.start(directory, null, 4566, docker)));
        assertEquals(id, id(StateDirectories.start(directory, null, 4577, docker)));
        assertEquals(id, id(StateDirectories.start(directory, null, 4566, docker)));
    }

    @Test
    void aDirectoryUsedOnOnePortAsksDockerNothingAfterItsFirstStart() {
        StateDirectories.start(directory, null, 4566, docker);
        clearInvocations(docker);
        StateDirectories.start(directory, null, 4566, docker);

        verifyNoInteractions(docker);
    }

    @Test
    void aCopiedDirectoryGetsAnIdOfItsOwn() throws IOException {
        Path original = Files.createDirectory(directory.resolve("original"));
        String id = id(StateDirectories.start(original, null, 4566, docker));
        Path copy = Files.createDirectory(directory.resolve("copy"));
        Files.copy(original.resolve(StateDirectoryId.FILE), copy.resolve(StateDirectoryId.FILE),
                StandardCopyOption.COPY_ATTRIBUTES);

        String copied = id(StateDirectories.start(copy, null, 4577, docker));

        assertNotEquals(id, copied);
        assertEquals(copied, id(StateDirectories.start(copy, null, 4577, docker)));
        assertEquals(id, id(StateDirectories.start(original, null, 4566, docker)));
        assertTrue(volumes.isEmpty(), "the copy was never used on the original's port");
    }

    @Test
    void aDirectoryRestoredInPlaceGetsANewId() throws IOException {
        String id = id(StateDirectories.start(directory, null, 4566, docker));
        Path file = directory.resolve(StateDirectoryId.FILE);
        Path restored = directory.resolve("restored");
        Files.copy(file, restored, StandardCopyOption.COPY_ATTRIBUTES);
        Files.move(restored, file, StandardCopyOption.REPLACE_EXISTING);

        assertNotEquals(id, id(StateDirectories.start(directory, null, 4566, docker)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "null", "{\"id\":\"x\"}", "{\"id\":null,\"place\":null,\"owners\":null}"})
    void aBrokenFileIsReplaced(String content) throws IOException {
        Files.writeString(directory.resolve(StateDirectoryId.FILE), content);

        String id = id(StateDirectories.start(directory, null, 4566, docker));

        assertTrue(id.matches("[0-9a-f]{32}"), id);
        assertEquals(id, id(StateDirectories.start(directory, null, 4566, docker)));
    }

    @Test
    void aFlociThatKeepsItsStateInMemoryHasNoId() {
        EmulatorConfig config = StateDirectories.config(directory, null, 4566);
        when(config.storage().mode()).thenReturn("memory");
        StorageFactory storage = mock(StorageFactory.class);

        new StateDirectoryId(config, storage, docker).load();

        assertEquals(Optional.empty(), StateDirectoryId.of(config));
        assertEquals("4566", FlociOwnership.namePort(config));
        verifyNoInteractions(storage);
        assertFalse(Files.exists(directory.resolve(StateDirectoryId.FILE)));
    }

    // Catches: a directory whose records name an instance or a cluster, but that has no ID to put on it.
    @ParameterizedTest
    @CsvSource({"ec2, persistent", "ec2, hybrid", "aps, wal", "emrserverless, persistent", "redshift, persistent"})
    void aServiceWithItsRecordsInTheDirectoryGivesAFlociInMemoryItsId(String service, String mode) {
        EmulatorConfig mixed = StateDirectories.startMixed(directory, 4566, "memory", Map.of(service, mode), docker);

        assertEquals(id(mixed), id(StateDirectories.start(directory, null, 4566, docker)));
    }

    @Test
    void servicesThatAreInMemoryAsWellGiveAFlociInMemoryNoId() {
        EmulatorConfig config = StateDirectories.startMixed(directory, 4566, "memory", Map.of("ec2", "memory"), docker);

        assertEquals(Optional.empty(), StateDirectoryId.of(config));
        assertFalse(Files.exists(directory.resolve(StateDirectoryId.FILE)));
    }

    /** The names are those of EC2's networks and routers, which are found again only where its records are. */
    @Test
    void theNamesKeepTheFirstPortWhileEc2KeepsItsRecordsInTheDirectory() {
        StateDirectories.start(directory, null, 4566, docker);

        assertEquals("4566", FlociOwnership.namePort(
                StateDirectories.startMixed(directory, 4577, "memory", Map.of("ec2", "persistent"), docker)));
        assertEquals("4577", FlociOwnership.namePort(
                StateDirectories.startMixed(directory, 4577, "memory", Map.of("aps", "persistent"), docker)));
        assertEquals("4577", FlociOwnership.namePort(
                StateDirectories.startMixed(directory, 4577, "persistent", Map.of("ec2", "memory"), docker)));
    }

    // Catches: a service that leaves what another state directory keeps alone and can have a storage mode of its own, but
    // whose mode nobody asks for: its records in the directory would give it no ID, or its records in memory one.
    @Test
    void everyServiceThatLeavesAnotherDirectorysThingsAloneHasItsOwnModeAsked() throws IOException {
        Pattern asks = Pattern.compile("\\.(keptByAnotherState|ofAnotherState|removeStaleDataContainerStrict)\\(");
        Path services = Path.of("src/main/java/io/floci/aws/services");
        Set<String> asking = new TreeSet<>();
        try (Stream<Path> sources = Files.walk(services)) {
            for (Path source : sources.filter(file -> file.toString().endsWith(".java")).toList()) {
                if (asks.matcher(Files.readString(source)).find()) {
                    asking.add(services.relativize(source).getName(0).toString());
                }
            }
        }
        assertEquals(Set.of("aps", "ec2", "ecr", "eks", "emr", "emrserverless", "redshift"), asking);

        Set<String> withAModeOfTheirOwn = Arrays.stream(EmulatorConfig.ServiceStorageOverrides.class.getMethods())
                .map(Method::getName).filter(asking::contains).collect(Collectors.toSet());
        assertEquals(withAModeOfTheirOwn,
                StateDirectoryId.ownModes(StateDirectories.config(directory, null, 4566)).keySet());
    }

    @Test
    void aFileThatCannotBeWrittenLeavesNoId() throws IOException {
        // A directory with an entry in it, which no rename replaces.
        Files.createDirectories(directory.resolve(StateDirectoryId.FILE).resolve("entry"));

        assertEquals(Optional.empty(), StateDirectoryId.of(StateDirectories.start(directory, null, 4566, docker)));
    }

    @Test
    void aSecondFlociOnTheDirectoryFailsBeforeItKnowsTheId() {
        StorageFactory first = new StorageFactory(settings());
        StorageFactory second = new StorageFactory(settings());
        EmulatorConfig config = StateDirectories.config(directory, null, 4566);
        try {
            new StateDirectoryId(config, first, docker).load();
            String id = id(config);
            EmulatorConfig other = StateDirectories.config(directory, null, 4577);

            assertThrows(RuntimeException.class, () -> new StateDirectoryId(other, second, docker).load());

            assertEquals(Optional.empty(), StateDirectoryId.of(other));
            assertTrue(volumes.isEmpty(), "it never says that the directory left the first one's port");
            first.releaseDataDirectory();
            assertEquals(id, id(StateDirectories.start(directory, null, 4566, docker)));
        } finally {
            first.releaseDataDirectory();
            second.releaseDataDirectory();
        }
    }

    @Test
    void eachPortTheDirectoryLeftIsNotedInDocker() {
        String id = id(StateDirectories.start(directory, null, 4566, docker));

        StateDirectories.start(directory, null, 4577, docker);
        assertEquals(List.of(id + "@4566"), moved());

        StateDirectories.start(directory, null, 4588, docker);
        assertEquals(List.of(id + "@4566", id + "@4577"), moved());

        volumes.clear();
        StateDirectories.start(directory, null, 4577, docker);
        assertEquals(List.of(id + "@4566", id + "@4588"), moved(), "removed ones are made again, the port in use not");

        StateDirectories.start(directory, null, 4566, docker);
        assertEquals(List.of(id + "@4577", id + "@4588"), moved());
    }

    @Test
    void portsOfAnotherResourceNamespaceAreNotNoted() {
        String id = id(StateDirectories.start(directory, "alpha", 4566, docker));

        StateDirectories.start(directory, "beta", 4577, docker);
        assertEquals(List.of(), moved(), "beta uses nothing alpha created");

        StateDirectories.start(directory, "alpha", 4577, docker);
        assertEquals(List.of("alpha/" + id + "@alpha/4566"), moved());
    }

    /** How a Docker that refuses, and one that is not there, answer. */
    static List<RuntimeException> noDocker() {
        return List.of(new DockerException("no Docker", 500), new RuntimeException(new IOException("no socket")));
    }

    @ParameterizedTest
    @MethodSource("noDocker")
    void withoutTheNoteInDockerThereIsNoId(RuntimeException failure) {
        StateDirectories.start(directory, null, 4566, docker);
        DockerClient absent = mock(DockerClient.class);
        when(absent.listVolumesCmd()).thenThrow(failure);

        EmulatorConfig moved = StateDirectories.start(directory, null, 4577, absent);

        assertEquals(Optional.empty(), StateDirectoryId.of(moved));
        assertEquals("4566", FlociOwnership.namePort(moved));
        verify(absent, never()).removeVolumeCmd(anyString());
        assertTrue(StateDirectoryId.of(StateDirectories.start(directory, null, 4577, docker)).isPresent());
        assertEquals(1, volumes.size());
    }

    @Test
    void namesKeepTheFirstPort() {
        assertEquals("4566", FlociOwnership.namePort(StateDirectories.start(directory, null, 4566, docker)));
        assertEquals("4566", FlociOwnership.namePort(StateDirectories.start(directory, null, 4577, docker)));
        assertEquals("4566", FlociOwnership.namePort(StateDirectories.start(directory, null, 4588, docker)));
    }

    // Catches: a Floci that finds the networks of the one that left its port under the names it gives its own.
    @Test
    void onAPortAnotherFlociLeftNamesAreTheNewOnesOwn() throws IOException {
        Path first = Files.createDirectory(directory.resolve("first"));
        StateDirectories.start(first, null, 4566, docker);
        StateDirectories.start(first, null, 4577, docker);
        Path second = Files.createDirectory(directory.resolve("second"));

        EmulatorConfig config = StateDirectories.start(second, null, 4566, docker);

        assertEquals("4566-" + id(config).substring(0, 8), FlociOwnership.namePort(config));
        volumes.clear();
        assertEquals(FlociOwnership.namePort(config),
                FlociOwnership.namePort(StateDirectories.start(second, null, 4566, docker)));
    }

    @ParameterizedTest
    @MethodSource("noDocker")
    void withoutDockerAtTheFirstStartNamesHaveThePort(RuntimeException failure) {
        DockerClient absent = mock(DockerClient.class);
        when(absent.listVolumesCmd()).thenThrow(failure);

        EmulatorConfig config = StateDirectories.start(directory, null, 4566, absent);

        assertTrue(StateDirectoryId.of(config).isPresent());
        assertEquals("4566", FlociOwnership.namePort(config));
    }

    private List<String> moved() {
        return volumes.values().stream().map(labels -> labels.get(ContainerStorageHelper.STATE_MOVED_LABEL)).toList();
    }

    private static String id(EmulatorConfig config) {
        return StateDirectoryId.of(config).orElseThrow();
    }

    private StorageSettings settings() {
        return new StorageSettings() {
            @Override
            public String persistentPath() {
                return directory.toString();
            }

            @Override
            public String mode() {
                return StorageSettings.PERSISTENT;
            }

            @Override
            public long walCompactionIntervalMs() {
                return 60_000;
            }
        };
    }
}
