package io.floci.aws.services.redshift;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/** Deletes directories of snapshot dumps, of which each account has one of its own under a service's root. */
public final class SnapshotDumpDirectories {
    private SnapshotDumpDirectories() {
    }

    /**
     * Deletes the account's directory under {@code root}, copies in other Regions included, and throws when a file
     * cannot be deleted. An id that names no directory of its own there is refused, so no other account's dump goes.
     */
    public static void deleteOfAccount(Path root, String accountId) {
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

    /** Deletes {@code directory} with everything in it, if it is there. */
    public static void delete(Path directory) throws IOException {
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
