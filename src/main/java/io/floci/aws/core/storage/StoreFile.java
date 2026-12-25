package io.floci.aws.core.storage;

import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFiles;
import io.floci.core.storage.StorageJson;
import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.type.TypeReference;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * Reads the JSON file of a store, and fails the load when that cannot be done. A store that started empty instead would
 * answer as if its resources, policies or revocations had never been, and its next write would replace the file.
 * {@link #replaceSynced} writes the file so that a power failure does not leave one that cannot be read.
 */
final class StoreFile {

    private StoreFile() {
    }

    static <M extends Map<?, ?>> M read(Path file, TypeReference<M> type) {
        try {
            M entries = StorageJson.mapper().readValue(file.toFile(), type);
            requireEntries(file, entries);
            return entries;
        } catch (JacksonException e) {
            throw unreadable(file, e);
        }
    }

    /**
     * Replaces the file once the new one is on the disk. A rename can get there before the bytes of the file it
     * renames, and a power failure in between leaves an empty file in the place of the old one. The sync takes
     * milliseconds: a write that a request waits for goes without it.
     */
    static void replaceSynced(Path file, StorageFiles.ContentWriter content, Sync sync) throws IOException {
        StorageFiles.writeAtomically(file, written -> {
            content.write(written);
            sync.force(written);
        });
    }

    /** Puts the bytes of the file on the disk. A channel would fail that on an interrupted thread, as at a shutdown. */
    static void force(Path file) throws IOException {
        try (FileOutputStream written = new FileOutputStream(file.toFile(), true)) {
            written.getFD().sync();
        }
    }

    @FunctionalInterface
    interface Sync {
        void force(Path file) throws IOException;
    }

    static StorageException unreadable(Path file, Exception cause) {
        String reason = cause.getMessage();
        if (cause instanceof JacksonException undecodable) {
            TokenStreamLocation place = undecodable.getLocation();
            reason = undecodable.getOriginalMessage() + (place == null || place.getLineNr() < 1 ? ""
                    : " at line " + place.getLineNr() + ", column " + place.getColumnNr());
        }
        return new StorageException("Cannot load the store file " + file + ": it cannot be read (" + reason
                + "). The file was left as it is. Start the newer version of Floci again if one wrote it, put a "
                + "readable copy in its place, or stop Floci and move the file away to start without what it holds",
                cause);
    }

    /** Fails for a file that decoded to a null, or to a map with a null in it, which no store can hold. */
    static void requireEntries(Path file, Map<?, ?> entries) {
        if (entries == null || entries.containsValue(null)) {
            throw unreadable(file, new IOException("it is null or holds a null"));
        }
    }
}
