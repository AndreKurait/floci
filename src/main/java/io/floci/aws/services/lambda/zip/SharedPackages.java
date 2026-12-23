package io.floci.aws.services.lambda.zip;

import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.CopyObjectOptions;
import io.floci.aws.services.s3.model.CopySourceConditions;
import io.floci.aws.services.s3.model.S3Object;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Unpacks a package once for all functions of an account that name the same S3 object. The first one unpacks it, and
 * each other one gets a copy of its files, which takes a fraction of the time and, where the filesystem shares the
 * bytes of copies, nearly no room. Each function has files of its own, so a change of one function's files reaches no
 * other one.
 *
 * <p>Nothing is kept for later: the files are those of the last function that got them. When it is deleted, gets other
 * code or has a file changed on the host, the next function unpacks the package again.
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

    /** A function that has the package, its files unchanged since {@code since} and its ZIP stored with {@code eTag}. */
    private record Unpacked(Destination at, FileTime since, String eTag, String sha256) { }

    private final S3Service s3Service;
    private final Map<Source, Unpacked> unpacked = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Source, Unpacked> eldest) {
                    return size() > MAX_REMEMBERED;
                }
            });
    private final ReentrantLock[] locks = Stream.generate(ReentrantLock::new).limit(LOCKS).toArray(ReentrantLock[]::new);
    /** Cleared where the filesystem doesn't tell when a file changed: functions would wait for files they can't get. */
    private volatile boolean sharing = true;

    public SharedPackages(S3Service s3Service) {
        this.s3Service = s3Service;
    }

    /**
     * The package {@code source} for the function at {@code destination}: a copy of another function's files, or what
     * {@code zip} stages when no function has them. Until the caller closes the latter, other functions that want the
     * same package wait for its files, so a caller takes no lock meanwhile that one of them could hold.
     */
    public DeploymentPackage open(Source source, Destination destination, Zip zip) throws IOException {
        if (!sharing) {
            return zip.stage();
        }
        ReentrantLock lock = locks[Math.floorMod(source.hashCode(), LOCKS)];
        while (true) {
            Unpacked known = unpacked.get(source);
            if (known != null) {
                DeploymentPackage copy = copy(source, known, destination);
                if (copy != null) {
                    return copy;
                }
                unpacked.remove(source, known);
            }
            lock.lock();
            boolean staged = false;
            try {
                if (unpacked.containsKey(source)) {
                    // Unpacked while this one waited. It is copied without the lock, beside the others' copies.
                    continue;
                }
                DeploymentPackage opened = zip.stage();
                opened.awaited(source, lock::unlock);
                staged = true;
                return opened;
            } finally {
                if (!staged) {
                    lock.unlock();
                }
            }
        }
    }

    /** Remembers that the function at {@code destination} has got the files of {@code zip}. */
    public void installed(DeploymentPackage zip, Destination destination) {
        if (zip.source() == null || zip.storedETag() == null) {
            // Not from S3, or without a stored ZIP that another function could get.
            return;
        }
        try {
            FileTime since = FileTrees.timeAfterChanges(destination.codePath().toAbsolutePath().getParent());
            unpacked.put(zip.source(), new Unpacked(destination, since, zip.storedETag(), zip.sha256()));
        } catch (UnsupportedOperationException e) {
            sharing = false;
            LOG.infov("Each Lambda function unpacks its package itself: {0}", e.getMessage());
        } catch (IOException e) {
            LOG.debugv(e, "The package at {0} is not shared", destination.codePath());
        }
    }

    /** The files of {@code known} beside {@code destination}, ready to be installed there. Null when they are gone or changed. */
    private DeploymentPackage copy(Source source, Unpacked known, Destination destination) {
        Path codePath = destination.codePath().toAbsolutePath().normalize();
        Path staging = codePath.resolveSibling(codePath.getFileName() + ".floci-staging-" + UUID.randomUUID());
        try {
            if (!known.at().equals(destination)) {
                // First, as it takes no time and fails when that function has other code or none any more. In the
                // functions' account, because a caller from another one has a tasks bucket of the same name.
                RequestScopes.callInAccount(source.account(), null, () -> s3Service.copyObject(
                        known.at().bucket(), known.at().key(), destination.bucket(), destination.key(),
                        new CopyObjectOptions().withCopySourceConditions(
                                new CopySourceConditions(known.eTag(), null, null, null))));
            }
            FileTrees.copy(known.at().codePath(), staging, known.since());
            return DeploymentPackage.unpackedAt(staging, source, known.sha256(), known.eTag());
        } catch (IOException | RuntimeException e) {
            LOG.debugv(e, "The package at {0} cannot be copied, unpacking it again", known.at().codePath());
        }
        try {
            FileTrees.delete(staging);
        } catch (IOException e) {
            LOG.warnv("Could not delete {0}: {1}", staging, e.getMessage());
        }
        return null;
    }
}
