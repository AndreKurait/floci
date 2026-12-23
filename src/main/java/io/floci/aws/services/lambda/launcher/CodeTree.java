package io.floci.aws.services.lambda.launcher;

import io.floci.aws.core.common.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/** An unpacked package on disk: the tar that carries it into a container, and the digest of what that tar holds. */
final class CodeTree {

    private CodeTree() {
    }

    /** The digest of every file's path and content, the same for equal trees wherever they are. */
    static String digest(Path root) throws IOException {
        MessageDigest digest = sha256();
        read(root, null, digest);
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Writes the tree as a tar. GNU long names keep a path of any length whole. Every file is executable, as a
     * package is unpacked without its file modes.
     */
    static void writeTar(Path root, OutputStream out) throws IOException {
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            read(root, tar, null);
        }
    }

    /** {@link #writeTar}, returning the {@link #digest} of what was written. */
    static String writeTarDigested(Path root, OutputStream out) throws IOException {
        MessageDigest digest = sha256();
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            read(root, tar, digest);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void read(Path root, TarArchiveOutputStream tar, MessageDigest digest) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        for (Path file : files(root)) {
            String name = root.relativize(file).toString();
            long size = Files.size(file);
            if (digest != null) {
                digest.update(name.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(ByteBuffer.allocate(Long.BYTES).putLong(size).flip());
            }
            if (tar != null) {
                TarArchiveEntry entry = new TarArchiveEntry(name);
                entry.setSize(size);
                entry.setMode(0755);
                tar.putArchiveEntry(entry);
            }
            try (InputStream in = Files.newInputStream(file)) {
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    if (digest != null) {
                        digest.update(buffer, 0, read);
                    }
                    if (tar != null) {
                        tar.write(buffer, 0, read);
                    }
                }
            }
            if (tar != null) {
                tar.closeArchiveEntry();
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Sorted, since equal trees may be listed in different orders. */
    private static List<Path> files(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(path -> !Files.isDirectory(path)).sorted().toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
