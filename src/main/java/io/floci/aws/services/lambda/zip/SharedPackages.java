package io.floci.aws.services.lambda.zip;

import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.CopyObjectOptions;
import io.floci.aws.services.s3.model.CopySourceConditions;
import io.floci.aws.services.s3.model.S3Object;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Unpacks a package once for all functions of an account that name the same S3 object. The first one unpacks it, and
 * each other one leads to the same directory ({@link CodeStore}), which takes neither time nor room. A deployment or a
 * deletion of one function leaves the package to the others.
 *
 * <p>Nothing is kept for later. When no function has the package any more, when the last one that got it is deleted or
 * gets other code, or when a file was changed on the host, the next function unpacks the package again.
 */
public final class SharedPackages {

    private static final Logger LOG = Logger.getLogger(SharedPackages.class);
    private static final int MAX_REMEMBERED = 1_000;
    private static final int LOCKS = 64;

    /**
     * One write of an S3 object, as the functions of {@code account} share it: another upload to the same key is another
     * source, also with the same content.
     */
    public record Source(String account, String bucket, String key, String versionId, String generation, String eTag,
                         Instant lastModified, long size) {

        public static Source of(String account, S3Object object) {
            return new Source(account, object.getBucketName(), object.getKey(), object.getVersionId(),
                    object.getDataGeneration(), object.getETag(), object.getLastModified(), object.getSize());
        }
    }

    /** Where a function's package goes: its files to {@code codePath}, the ZIP as it is to {@code key} of {@code bucket}. */
    public record Destination(Path codePath, String bucket, String key) { }

    /** What {@link #open} hands out for a package no function has unpacked. */
    public interface Zip {
        DeploymentPackage stage() throws IOException;
    }

    /**
     * A package that functions have: its {@code directory}, unchanged since {@code since}, and its ZIP, which is stored with
     * {@code eTag} for the function that got the package last.
     */
    private record Unpacked(Path directory, FileTime since, Destination at, String eTag, String sha256) { }

    private final S3Service s3Service;
    private final CodeStore codeStore;
    private final Map<Source, Unpacked> unpacked = remembered();
    /** The SHA-256 of each package that was read, which tells the next function whether it has that one already. */
    private final Map<Source, String> digests = remembered();
    private final ReentrantLock[] locks = Stream.generate(ReentrantLock::new).limit(LOCKS).toArray(ReentrantLock[]::new);
    /**
     * Cleared where the filesystem has no symbolic links or doesn't tell when a file changed: functions would wait for
     * files they can't get.
     */
    private volatile boolean sharing = true;

    public SharedPackages(S3Service s3Service, CodeStore codeStore) {
        this.s3Service = s3Service;
        this.codeStore = codeStore;
    }

    private static <T> Map<Source, T> remembered() {
        return Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Source, T> eldest) {
                return size() > MAX_REMEMBERED;
            }
        });
    }

    /**
     * The package {@code source} for the function at {@code destination}: a link to the files other functions have, or
     * what {@code zip} stages when none has them. Until the caller closes the latter, other functions that want the
     * same package wait for its files, so a caller takes no lock meanwhile that one of them could hold.
     *
     * @param had the SHA-256 of the package that the function keeps if this is the same one, or null to get it anyway
     * @return null when the function keeps the package it has
     */
    public DeploymentPackage open(Source source, Destination destination, String had, Zip zip) throws IOException {
        if (!sharing) {
            return unlessKept(had, zip.stage());
        }
        ReentrantLock lock = locks[Math.floorMod(source.hashCode(), LOCKS)];
        while (true) {
            if (keeps(had, digests.get(source))) {
                return null;
            }
            Unpacked known = unpacked.get(source);
            if (known != null) {
                DeploymentPackage linked = link(source, known, destination);
                if (linked != null) {
                    return linked;
                }
                unpacked.remove(source, known);
            }
            lock.lock();
            boolean staged = false;
            try {
                if (unpacked.containsKey(source) || keeps(had, digests.get(source))) {
                    // Read while this one waited.
                    continue;
                }
                DeploymentPackage opened = zip.stage();
                digests.put(source, opened.sha256());
                opened = unlessKept(had, opened);
                if (opened != null) {
                    opened.awaited(source, lock::unlock);
                    staged = true;
                }
                return opened;
            } finally {
                if (!staged) {
                    lock.unlock();
                }
            }
        }
    }

    private static boolean keeps(String had, String uploaded) {
        return had != null && had.equals(uploaded);
    }

    private static DeploymentPackage unlessKept(String had, DeploymentPackage opened) {
        if (!keeps(had, opened.sha256())) {
            return opened;
        }
        opened.close();
        return null;
    }

    /** Remembers that the function at {@code destination} has got the files of {@code zip}. */
    public void installed(DeploymentPackage zip, Destination destination) {
        if (zip.source() == null || zip.storedETag() == null) {
            // Not from S3, or without a stored ZIP that another function could get.
            return;
        }
        try {
            Path directory = codeStore.packageAt(destination.codePath());
            if (directory != null) {
                Unpacked known = unpacked.get(zip.source());
                FileTime since = known != null && known.directory().equals(directory) ? known.since()
                        : FileTrees.timeAfterChanges(directory.getParent());
                unpacked.put(zip.source(), new Unpacked(directory, since, destination, zip.storedETag(), zip.sha256()));
            } else if (Files.isDirectory(destination.codePath(), LinkOption.NOFOLLOW_LINKS)) {
                throw new UnsupportedOperationException(destination.codePath() + " cannot be a symbolic link");
            }
        } catch (UnsupportedOperationException e) {
            sharing = false;
            LOG.infov("Each Lambda function unpacks its package itself: {0}", e.getMessage());
        } catch (IOException e) {
            LOG.debugv(e, "The package at {0} is not shared", destination.codePath());
        }
    }

    /** The package {@code known} for the function at {@code destination}. Null when it is gone or has changed. */
    private DeploymentPackage link(Source source, Unpacked known, Destination destination) {
        Path link = null;
        try {
            link = codeStore.link(known.directory(), destination.codePath());
            if (link == null) {
                return null;
            }
            if (!known.at().equals(destination)) {
                // Fails when that function has other code or none any more. In the functions' account, because a caller
                // from another one has a tasks bucket of the same name.
                RequestScopes.callInAccount(source.account(), null, () -> s3Service.copyObject(
                        known.at().bucket(), known.at().key(), destination.bucket(), destination.key(),
                        new CopyObjectOptions().withCopySourceConditions(
                                new CopySourceConditions(known.eTag(), null, null, null))));
            }
            if (FileTrees.isUnchangedSince(known.directory(), known.since())) {
                Path staged = link;
                return DeploymentPackage.linked(staged, source, known.sha256(), known.eTag(),
                        () -> codeStore.discard(staged));
            }
            LOG.debugv("The package at {0} has changed, unpacking it again", known.directory());
        } catch (IOException | RuntimeException e) {
            LOG.debugv(e, "The package at {0} cannot be shared, unpacking it again", known.directory());
        }
        if (link != null) {
            codeStore.discard(link);
        }
        return null;
    }
}
