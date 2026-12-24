package io.floci.aws.core.storage;

import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.RegionalUpgradeScenarios.Scenario;
import io.floci.aws.core.storage.RegionalUpgradeScenarios.Views;
import io.floci.aws.testing.StorageFactories;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static io.floci.aws.core.storage.RegionalUpgradeScenarios.ACCOUNT;
import static io.floci.aws.core.storage.RegionalUpgradeScenarios.ANSWERS;
import static io.floci.aws.core.storage.RegionalUpgradeScenarios.FILE;
import static io.floci.aws.core.storage.RegionalUpgradeScenarios.TYPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Reads the volumes {@link RegionalUpgradeScenarios} describes, which a build from before versioned regional datasets
 * wrote, and compares every answer with the one that build gave. Whether {@code floci.partitions.allow-unknown-regions}
 * is set decides only which Regions a request may come from, so the answers in known Regions are those without it.
 *
 * <p>The fixtures must stay byte for byte: if a change makes these tests fail, an upgrade loses what users stored.
 * Never regenerate them to make it pass.
 */
class RegionalUpgradeFixtureTest {

    private static final String DIGEST = "95dd7f565e4bc994439af9b9a8051bb061de1a225b48022a8bb1984a4c78837e";
    private static final Views TODAY = (factory, regions, profile) ->
            new RegionScopedStorage<>(factory, regions, "appconfig", FILE, TYPE, profile);

    @TempDir
    Path temp;

    static List<Scenario> scenarios() {
        return RegionalUpgradeScenarios.SCENARIOS;
    }

    static Stream<Arguments> requests() {
        return scenarios().stream().flatMap(scenario -> Stream.of("us-east-1", "lab-cd-1").flatMap(region ->
                Stream.of(false, true)
                        .filter(reversed -> !reversed || !"append-persistent!-hybrid".equals(scenario.name()))
                        .map(reversed -> Arguments.of(scenario, region, reversed))));
    }

    @Test
    void fixturesAreUnchanged() throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        Path root = root();
        try (Stream<Path> all = Files.walk(root)) {
            for (Path file : all.filter(Files::isRegularFile).toList()) {
                files.put(root.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file));
            }
        }
        MessageDigest digest = sha256();
        files.forEach((name, bytes) -> {
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            digest.update(bytes);
        });
        assertEquals(DIGEST, HexFormat.of().formatHex(digest.digest()));
    }

    /**
     * At the upgrade and after a restart, and without changing a byte of what an older build would read again. Which
     * file is older matters only to a journal hybrid mode finds beside its file.
     */
    @ParameterizedTest
    @MethodSource("requests")
    void everyRequestFindsWhatTheOldBuildFound(Scenario scenario, String defaultRegion, boolean reversed)
            throws IOException {
        Path volume = install(scenario, "volume", reversed);
        for (int start = 0; start < 2; start++) {
            assertEquals(expected(scenario, defaultRegion), answers(scenario, volume, defaultRegion));
        }
        StorageFactory factory = RegionalUpgradeScenarios.factory(volume, scenario.mode(), ACCOUNT);
        try {
            RegionScopedStorage<String> view = TODAY.open(factory,
                    RegionalStores.resolver("lab-cd-1", defaultRegion), scenario.profile());
            view.put("item", "written since");
            view.delete("app/env");
        } finally {
            factory.shutdownAll();
        }
        assertOldFilesUnchanged(scenario, volume);
    }

    @ParameterizedTest
    @MethodSource("scenarios")
    void anImportStoppedBeforeItsReceiptIsDoneAgainFromTheOldFiles(Scenario scenario) throws IOException {
        Path volume = install(scenario, "stopped", false);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(scenario.mode());
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory stopped = new StorageFactory(StorageFactories.config(volume, ACCOUNT), access,
                (path, receipt) -> { throw new IOException("stopped"); });
        try {
            assertThrows(RuntimeException.class,
                    () -> TODAY.open(stopped, RegionalStores.resolver("us-east-1"), scenario.profile()));
        } finally {
            stopped.releaseDataDirectory();
        }
        assertOldFilesUnchanged(scenario, volume);
        assertEquals(expected(scenario, "us-east-1"), answers(scenario, volume, "us-east-1"));
    }

    /** An older build gives no error on an upgraded volume, so the import says which file it would read. */
    @Test
    void theImportLogNamesTheFileAnOlderBuildWouldStillRead() throws IOException {
        Scenario scenario = scenarios().getFirst();
        Path volume = install(scenario, "logged", false);
        assertEquals(1, imports(scenario, volume));
        assertEquals(0, imports(scenario, volume), "only at the upgrade");
        assertEquals(0, imports(scenario, Files.createDirectory(temp.resolve("new"))), "nothing to upgrade");
    }

    @Test
    void memoryModeReadsAndWritesNoFile() throws IOException {
        Scenario scenario = scenarios().getFirst();
        Path volume = install(scenario, "memory", false);
        StorageFactory factory = RegionalUpgradeScenarios.factory(volume, "memory", ACCOUNT);
        try {
            RegionScopedStorage<String> view = TODAY.open(factory, RegionalStores.resolver("us-east-1"),
                    scenario.profile());
            assertEquals(Set.of(), view.keys());
            view.put("item", "in memory");
        } finally {
            factory.shutdownAll();
        }
        assertOldFilesUnchanged(scenario, volume);
        assertFalse(Files.exists(volume.resolve("regional-v2")));
    }

    private static long imports(Scenario scenario, Path volume) {
        StorageFactory factory = RegionalUpgradeScenarios.factory(volume, scenario.mode(), ACCOUNT);
        try {
            return LogCapture.formattedFromThisThread(RegionalStorageDataset.class, () ->
                            TODAY.open(factory, RegionalStores.resolver("us-east-1"), scenario.profile())).stream()
                    .filter(message -> message.contains("Imported " + FILE + " into the regional layout")).count();
        } finally {
            factory.shutdownAll();
        }
    }

    private static List<String> answers(Scenario scenario, Path volume, String defaultRegion) {
        List<String> lines = new ArrayList<>();
        for (String line : expected(scenario, defaultRegion)) {
            String[] request = line.split(" ", 5);
            if ("reads".equals(request[3])) {
                continue;
            }
            StorageFactory factory = RegionalUpgradeScenarios.factory(volume, scenario.mode(), request[1]);
            try {
                lines.addAll(RegionalUpgradeScenarios.answer(factory, scenario.profile(), TODAY, defaultRegion,
                        request[1], request[2]));
            } finally {
                factory.shutdownAll();
            }
        }
        return lines;
    }

    /**
     * The old build's answers, with two differences. The keys from before accounts, which it found only by name, are
     * listed too. And in a custom default Region it also took a record's key in the file, {@code lab-cd-1/item}, for
     * the name of a record of that Region: that was {@code item}, which is still found by its own name alone.
     */
    private static List<String> expected(Scenario scenario, String defaultRegion) {
        List<String> lines;
        try {
            lines = Files.readAllLines(fixture(scenario).resolve(ANSWERS)).stream()
                    .filter(line -> line.startsWith(defaultRegion + " ")).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        assertEquals(16, lines.size());
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < lines.size(); i += 2) {
            Map<String, String> listed = records(lines.get(i));
            Map<String, String> read = records(lines.get(i + 1));
            String inFile = lines.get(i).split(" ")[2] + "/";
            for (String key : List.copyOf(read.keySet())) {
                if (key.startsWith(inFile)) {
                    String name = key.substring(inFile.length());
                    assertEquals(read.get(name), read.remove(key), key);
                } else if (key.endsWith("before-accounts")) {
                    listed.put(key, read.get(key));
                }
                assertEquals(read.get(key), listed.get(key), key);
            }
            expected.add(withRecords(lines.get(i), listed));
            expected.add(withRecords(lines.get(i + 1), read));
        }
        return expected;
    }

    private static String withRecords(String line, Map<String, String> records) {
        return line.substring(0, line.indexOf('{')) + records;
    }

    private static Map<String, String> records(String line) {
        Map<String, String> records = new TreeMap<>();
        String listed = line.substring(line.indexOf('{') + 1, line.length() - 1);
        for (String record : listed.isEmpty() ? new String[0] : listed.split(", ")) {
            records.put(record.substring(0, record.indexOf('=')), record.substring(record.indexOf('=') + 1));
        }
        return records;
    }

    /** A copy of the volume whose files are as old as the old build left them, or in the opposite order. */
    private Path install(Scenario scenario, String name, boolean reversed) throws IOException {
        Path volume = Files.createDirectories(temp.resolve(name));
        String times = Files.readAllLines(fixture(scenario).resolve(ANSWERS)).getFirst();
        for (String written : times.substring("# ".length()).split(" ")) {
            String file = written.substring(0, written.indexOf('+'));
            long offset = Long.parseLong(written.substring(written.indexOf('+')));
            Files.copy(fixture(scenario).resolve(file), volume.resolve(file));
            Files.setLastModifiedTime(volume.resolve(file),
                    FileTime.fromMillis(1_700_000_000_000L + (reversed ? -offset : offset)));
        }
        return volume;
    }

    private static List<String> files(Scenario scenario) {
        try {
            return RegionalUpgradeScenarios.files(fixture(scenario));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void assertOldFilesUnchanged(Scenario scenario, Path volume) throws IOException {
        assertEquals(files(scenario), RegionalUpgradeScenarios.files(volume));
        for (String file : files(scenario)) {
            assertEquals(-1, Files.mismatch(fixture(scenario).resolve(file), volume.resolve(file)), file);
        }
    }

    private static Path fixture(Scenario scenario) {
        return root().resolve(scenario.directory());
    }

    private static Path root() {
        try {
            return Path.of(Objects.requireNonNull(
                    RegionalUpgradeFixtureTest.class.getResource("/regional-storage")).toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
