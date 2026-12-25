package io.floci.aws.core.storage;

import io.floci.core.storage.StorageFiles;
import io.floci.core.storage.StorageJson;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalFormat;
import io.floci.core.storage.WalStorage;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;

/** Preserves versioned core journals before opening the AWS-compatible journal writer. */
final class VersionedWalMigration {

    private VersionedWalMigration() {
    }

    static boolean isVersioned(Path journal) throws IOException {
        if (!Files.exists(journal)) {
            return false;
        }
        try (InputStream input = Files.newInputStream(journal)) {
            byte[] expected = WalFormat.header();
            byte[] actual = input.readNBytes(expected.length);
            if (actual.length == 0 || actual[0] != expected[0]) {
                return false;
            }
            if (!Arrays.equals(actual, expected)) {
                throw new IOException("Unsupported or incomplete versioned WAL header in " + journal);
            }
            return true;
        }
    }

    static <K, V> Map<K, V> read(Path snapshot, Path journal, TypeReference<Map<K, V>> type) {
        if (Files.exists(snapshot)) {
            StoreFile.read(snapshot, type); // The read below would move an unreadable file away and go on without it.
        }
        return WalStorage.readContents(snapshot, journal, type, WalDialect.AWS_CBOR);
    }

    static <K, V> void migrate(Path snapshot, Path journal, TypeReference<Map<K, V>> type) {
        try {
            if (!isVersioned(journal)) {
                return;
            }
            Map<K, V> contents = read(snapshot, journal, type);
            // Reserve a unique archive name; never replace a prior journal or migration archive.
            Path archive = Files.createTempFile(journal.toAbsolutePath().getParent(),
                    journal.getFileName() + ".core-v1-", ".migrated");
            try {
                Files.copy(journal, archive, StandardCopyOption.REPLACE_EXISTING);
                force(archive);
            } catch (IOException failure) {
                try {
                    Files.deleteIfExists(archive);
                } catch (IOException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
            StorageFiles.writeAtomically(snapshot, temporary -> {
                StorageJson.builder().enable(SerializationFeature.INDENT_OUTPUT).build()
                        .writeValue(temporary.toFile(), contents);
                force(temporary);
            });
            // Until the snapshot lands, the original journal remains authoritative. A retry after
            // snapshot replacement replays the same puts and deletes and reaches the same contents.
            Files.delete(journal);
        } catch (IOException failure) {
            throw new UncheckedIOException("Failed to preserve versioned WAL " + journal, failure);
        }
    }

    private static void force(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }
}
