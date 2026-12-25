package io.floci.aws.services.lambda.zip;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/**
 * A .zip package on its way to a function or layer: the bytes when they are already in memory,
 * a copy staged on disk so a package read from S3 is never held in the heap, or a link to its files when
 * another function has them already ({@link SharedPackages}).
 */
public final class DeploymentPackage implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(DeploymentPackage.class);

    private final byte[] bytes;
    private final Path file;
    private final Path link;
    private final long size;
    private final String sha256;
    private SharedPackages.Source source;
    private Runnable whenClosed;
    private String storedETag;

    private DeploymentPackage(byte[] bytes, Path file, long size, String sha256) {
        this(bytes, file, null, size, sha256);
    }

    private DeploymentPackage(byte[] bytes, Path file, Path link, long size, String sha256) {
        this.bytes = bytes;
        this.file = file;
        this.link = link;
        this.size = size;
        this.sha256 = sha256;
    }

    /**
     * The package {@code source}, which is unpacked where {@code link} leads and whose ZIP is stored for the function
     * already. {@code whenClosed} deletes the link unless {@link #deployTo} has put it into place.
     */
    static DeploymentPackage linked(Path link, SharedPackages.Source source, String sha256, String storedETag,
                                    Runnable whenClosed) {
        DeploymentPackage unpacked = new DeploymentPackage(null, null, link, source.size(), sha256);
        unpacked.source = source;
        unpacked.storedETag = storedETag;
        unpacked.whenClosed = whenClosed;
        return unpacked;
    }

    public static DeploymentPackage of(byte[] bytes) {
        return new DeploymentPackage(bytes, null, bytes.length,
                Base64.getEncoder().encodeToString(Digests.sha256(bytes)));
    }

    /**
     * Takes over {@code object} and closes it. S3 in memory mode already holds the bytes, and a
     * tasks bucket copy put from them shares them, so they are kept as they are. Otherwise the body
     * is staged in {@code stagingDir}, unless it is over the compressed limit extraction enforces.
     */
    public static DeploymentPackage read(S3Service.ObjectRead object, Path stagingDir) throws IOException {
        try (object) {
            byte[] held = object.object().getData();
            if (held != null) {
                return of(held);
            }
            long declared = object.object().getSize();
            if (ZipExtractor.S3_MAX_COMPRESSED_BYTES < declared) {
                return new DeploymentPackage(null, null, declared, null);
            }
            Files.createDirectories(stagingDir);
            // With the permissions of any other object of S3, as it becomes the function's stored ZIP (putObject).
            Path staged = stagingDir.resolve(ZipExtractor.STAGING + UUID.randomUUID() + ".zip");
            try {
                long size;
                // From one file straight to another, which writes nothing where the filesystem lets two files share it.
                try (OutputStream out = Files.newOutputStream(staged)) {
                    size = object.body().transferTo(out);
                }
                return new DeploymentPackage(null, staged, size, sha256(staged));
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(staged);
                throw e;
            }
        }
    }

    private static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            in.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), digest));
            return Base64.getEncoder().encodeToString(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Other functions that want {@code source} wait for its files until it is closed, which runs {@code whenClosed}. */
    void awaited(SharedPackages.Source source, Runnable whenClosed) {
        this.source = source;
        this.whenClosed = whenClosed;
    }

    /** The S3 object other functions may name as well, null for a package that comes from none. */
    SharedPackages.Source source() {
        return source;
    }

    /** The ETag of the object that holds the ZIP for the function, null when {@link #putObject} stored none. */
    String storedETag() {
        return storedETag;
    }

    public long size() {
        return size;
    }

    /** The base64 SHA-256 of the package, as Lambda reports it in {@code CodeSha256}. */
    public String sha256() {
        return sha256;
    }

    /**
     * Makes this the code of the function at {@code codePath}. {@code beforeInstall} stores the ZIP for the function, so it
     * runs only for a package that is not stored yet.
     */
    public void deployTo(CodeStore codeStore, Path codePath, ZipExtractor extractor, int maxEntries,
                         Runnable beforeInstall) throws IOException {
        if (link != null) {
            codeStore.install(link, codePath);
            return;
        }
        Path kept = codeStore.kept(codePath, sha256);
        if (kept != null) {
            beforeInstall.run();
            codeStore.install(codeStore.link(kept, codePath), codePath);
        } else {
            codeStore.deploy(codePath, sha256, directory -> extractTo(extractor, directory, maxEntries, beforeInstall));
        }
    }

    public void extractTo(ZipExtractor extractor, Path targetDir, int maxEntries, Runnable beforeInstall)
            throws IOException {
        if (file != null) {
            extractor.extractTo(file, targetDir, maxEntries, beforeInstall);
        } else if (bytes != null) {
            extractor.extractTo(bytes, targetDir, maxEntries, beforeInstall);
        } else {
            // Over the compressed limit, so never staged: rejected with the message a staged copy would get.
            ZipExtractor.checkLimits(maxEntries, size);
            throw new IllegalStateException("A package of " + size + " bytes passed the compressed limit");
        }
    }

    public void putObject(S3Service s3Service, String bucket, String key, String contentType) {
        S3Object stored;
        if (file == null) {
            stored = s3Service.putObject(bucket, key, bytes, contentType, Map.of());
        } else {
            try {
                stored = s3Service.putObjectFromFile(bucket, key, file, contentType, Map.of());
            } catch (IOException | JacksonException e) {
                throw new UncheckedIOException("Could not read the staged package " + file, JacksonExceptions.asIOException(e));
            }
        }
        storedETag = stored == null ? null : stored.getETag();
    }

    @Override
    public void close() {
        try {
            if (file != null) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            LOG.warnv("Could not delete the staged package {0}: {1}", file, e.getMessage());
        } finally {
            if (whenClosed != null) {
                whenClosed.run();
                whenClosed = null;
            }
        }
    }
}
