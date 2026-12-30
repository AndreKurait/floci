package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.MemoryRunDirectory;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Optional;
import java.util.stream.Stream;

/** Deletes directories of snapshot dumps, of which each account has one of its own under a service's root. */
public final class SnapshotDumpDirectories {
    private static final Logger LOG = Logger.getLogger(SnapshotDumpDirectories.class);

    private SnapshotDumpDirectories() {
    }

    /** Where a run puts the dumps of a service, under {@code name}: in memory mode in a directory of the run. */
    public static Path root(EmulatorConfig config, String name, boolean inMemory) {
        return MemoryRunDirectory.of(Path.of(config.storage().persistentPath()), inMemory).resolve(name)
                .toAbsolutePath().normalize();
    }

    /**
     * Deletes the dumps in the directory of a run in memory mode: at its stop its own, which no record names later, and
     * at its start what an earlier one could not delete.
     */
    public static void deleteOfMemoryRun(EmulatorConfig config, String name, boolean inMemory) {
        if (inMemory) {
            deleteAllForReset(config, name, true);
        }
    }

    /** {@link #root}, but empty for a run in memory mode while none has put anything there. */
    private static Optional<Path> existingRoot(EmulatorConfig config, String name, boolean inMemory) {
        return MemoryRunDirectory.existing(Path.of(config.storage().persistentPath()), inMemory)
                .map(directory -> directory.resolve(name).toAbsolutePath().normalize());
    }

    /**
     * Deletes the account's directory under {@link #root}, copies in other Regions included, and throws when a file
     * cannot be deleted. An id that names no directory of its own there is refused, so no other account's dump goes.
     */
    public static void deleteOfAccount(EmulatorConfig config, String name, boolean inMemory, String accountId) {
        existingRoot(config, name, inMemory).ifPresent(root -> deleteOfAccount(root, accountId));
    }

    private static void deleteOfAccount(Path root, String accountId) {
        Path directory = root.resolve(accountId).normalize();
        if (!root.equals(directory.getParent())) {
            throw new IllegalArgumentException("Not the dump directory of an account: " + directory);
        }
        try {
            delete(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete the snapshot dump directory " + directory, e);
        }
    }

    /**
     * Deletes every account's dumps under {@link #root} once a reset has wiped the records that name them. A file that
     * cannot be deleted is logged and left to the next reset, which needs no record to find it.
     */
    public static void deleteAllForReset(EmulatorConfig config, String name, boolean inMemory) {
        existingRoot(config, name, inMemory).ifPresent(SnapshotDumpDirectories::deleteAll);
    }

    private static void deleteAll(Path root) {
        try {
            delete(root);
        } catch (IOException e) {
            LOG.warnv(e, "Could not delete the snapshot dump directory {0} while clearing state", root);
        }
    }

    /** Deletes {@code directory} with everything in it, if it is there. */
    private static void delete(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
