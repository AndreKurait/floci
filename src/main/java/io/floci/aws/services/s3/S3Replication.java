package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import io.floci.aws.services.kms.KmsResourceType;
import io.floci.aws.services.s3.S3ReplicationConfiguration.Rule;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.InputStream;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

/**
 * Copies the object versions and delete markers the replication rules of their bucket match to the rules' destination
 * buckets, after the request that wrote them, as S3 does. It acts as the role of the replication configuration
 * ({@link S3ReplicationRole}). One thread replicates all versions of an object, in the order they were written.
 */
@ApplicationScoped
class S3Replication implements StartupHook, ShutdownHook {

    /** What {@code x-amz-replication-status} says of a version. */
    static final String PENDING = "PENDING";
    static final String COMPLETED = "COMPLETED";
    static final String FAILED = "FAILED";
    static final String REPLICA = "REPLICA";

    /** What S3 replicates of a version after it wrote its replica. */
    enum Change { TAGS, ACL, RETENTION, LEGAL_HOLD }

    private static final Logger LOG = Logger.getLogger(S3Replication.class);
    private static final int WORKERS = 4;
    private static final long STOP_WAIT_SECONDS = 2;

    private final S3Service s3;
    private final S3ReplicationRole access;
    private final S3KmsEncryption kms;
    private final List<ThreadPoolExecutor> workers =
            IntStream.range(0, WORKERS).mapToObj(S3Replication::worker).toList();
    /**
     * The versions with work queued or under way: a version is COMPLETED once the last of it has ended well. Read and
     * written under the monitor of the version's bucket.
     */
    private final Map<VersionId, Progress> underWay = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    private record VersionId(String account, String bucket, String key, String versionId) { }

    private record Progress(int tasks, boolean failed) { }

    /**
     * One version to replicate by {@code rules}: whole, or, where {@code existing}, only {@code changes} to the
     * replicas it has.
     */
    private record Task(S3OwnedBucket source, String key, String versionId, String role, List<Rule> rules,
                        Set<Change> changes, boolean existing) {

        VersionId id() {
            return new VersionId(source.account(), source.name(), key, versionId);
        }
    }

    @Inject
    S3Replication(S3Service s3, S3ReplicationRole access, S3KmsEncryption kms) {
        this.s3 = s3;
        this.access = access;
        this.kms = kms;
    }

    private static ThreadPoolExecutor worker(int index) {
        ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                task -> {
                    Thread thread = new Thread(task, "s3-replication-" + index);
                    thread.setDaemon(true);
                    return thread;
                });
        worker.allowCoreThreadTimeOut(true);
        return worker;
    }

    /** Replicates {@code version}, which was stored as {@link #PENDING}, by the rules {@code source} has now. */
    void replicate(S3OwnedBucket source, S3Object version) {
        S3ReplicationConfiguration configuration = configurationOf(source);
        List<Rule> rules = version.isDeleteMarker()
                ? configuration.rulesForDeleteMarker(version.getKey()) : configuration.rulesFor(version);
        submit(new Task(source, version.getKey(), version.getVersionId(), configuration.role(), rules,
                EnumSet.allOf(Change.class), false));
    }

    /** Replicates a change to {@code version}, which was replicated and is {@link #PENDING} again. */
    void replicateChange(S3OwnedBucket source, S3Object version, Change change) {
        S3ReplicationConfiguration configuration = configurationOf(source);
        submit(new Task(source, version.getKey(), version.getVersionId(), configuration.role(),
                configuration.rulesForChange(version), EnumSet.of(change), true));
    }

    private static S3ReplicationConfiguration configurationOf(S3OwnedBucket source) {
        return S3ReplicationConfiguration.stored(source.bucket().getReplicationConfiguration());
    }

    private void submit(Task task) {
        synchronized (task.source().bucket()) {
            Progress progress = underWay.getOrDefault(task.id(), new Progress(0, false));
            underWay.put(task.id(), new Progress(progress.tasks() + 1, progress.failed()));
        }
        int worker = Math.floorMod(Objects.hash(task.source().account(), task.source().name(), task.key()), WORKERS);
        try {
            workers.get(worker).execute(() -> run(task));
        } catch (RejectedExecutionException e) {
            // Floci is stopping. The version stays PENDING, and the next start replicates it.
            LOG.debugv("Not replicating {0}/{1} before Floci stops", task.source().name(), task.key());
        }
    }

    private void run(Task task) {
        boolean replicated = false;
        try {
            replicated = RequestScopes.callAsService(task.source().account(), task.source().region(),
                    () -> replicateToAll(task));
        } catch (RuntimeException e) {
            LOG.errorv(e, "S3 replication of {0}/{1} v={2} failed", task.source().name(), task.key(),
                    task.versionId());
        }
        end(task, replicated);
    }

    private void end(Task task, boolean replicated) {
        if (stopping && !replicated) {
            return;
        }
        // A change makes the version PENDING and is queued under one hold of this monitor, so that is not overwritten.
        synchronized (task.source().bucket()) {
            Progress progress = underWay.get(task.id());
            boolean failed = progress.failed() || !replicated;
            if (progress.tasks() > 1) {
                underWay.put(task.id(), new Progress(progress.tasks() - 1, failed));
                return;
            }
            underWay.remove(task.id());
            s3.setReplicationStatus(task.source(), task.key(), task.versionId(), failed ? FAILED : COMPLETED);
        }
    }

    /** Whether the version reached every destination, or was deleted before it could. */
    private boolean replicateToAll(Task task) {
        S3Object version = s3.storedVersion(task.source(), task.key(), task.versionId()).orElse(null);
        if (version == null) {
            return true;
        }
        if (task.rules().isEmpty()) {
            logFailure(task, "any bucket", new S3ReplicationFailure("SrcBucketReplicationConfigMissing",
                    "No replication rule of the bucket matches the object any more"));
            return false;
        }
        boolean replicated = true;
        for (Rule rule : task.rules()) {
            try {
                replicateTo(task, rule, version);
            } catch (S3ReplicationFailure failure) {
                logFailure(task, rule.destination().bucketArn(), failure);
                replicated = false;
            } catch (RuntimeException e) {
                LOG.warnv(e, "S3 did not replicate {0}/{1} v={2} to {3}", task.source().name(), task.key(),
                        task.versionId(), rule.destination().bucketArn());
                replicated = false;
            }
        }
        return replicated;
    }

    private static void logFailure(Task task, String destination, S3ReplicationFailure failure) {
        LOG.warnv("S3 did not replicate {0}/{1} v={2} to {3}: {4}: {5}", task.source().name(), task.key(),
                task.versionId(), destination, failure.reason(), failure.getMessage());
    }

    private void replicateTo(Task task, Rule rule, S3Object version) {
        S3OwnedBucket source = task.source();
        S3OwnedBucket destination = destination(source, rule);
        access.requireSourceBucket(task.role(), source);
        if (version.isDeleteMarker()) {
            // "By default, when replicating from a different AWS account, delete markers added to the source bucket
            // are not replicated" (S3 user guide, "What does Amazon S3 replicate?").
            if (rule.deleteMarkerStatus() == null && !source.account().equals(destination.account())) {
                return;
            }
            access.requireDeleteMarker(task.role(), destination, version.getKey());
            inDestination(destination, () -> {
                s3.storeReplicaDeleteMarker(destination, replicaOf(version, destination));
                return null;
            });
            return;
        }
        access.requireSourceObject(task.role(), source, version);
        S3ObjectEncryption encryption = encryptionOf(version, destination, rule);
        access.requireReplica(task.role(), destination, version.getKey(), encryption,
                rule.destination().ownerOverride());

        S3Object replica = replicaOf(version, destination);
        Set<Change> changes = EnumSet.copyOf(task.changes());
        if (rule.destination().storageClass() != null) {
            replica.setStorageClass(rule.destination().storageClass());
        }
        if (!access.replicatesTags(task.role(), source, version, destination)) {
            replica.setTags(new HashMap<>());
            changes.remove(Change.TAGS);
        }
        // With the owner override "Amazon S3 replicates only the object version, not the ACL" (S3 user guide, "Changing
        // the replica owner"), and the bucket owner enforced setting "mimics" it.
        if (rule.destination().ownerOverride() || destination.bucket().isObjectOwnershipEnforced()) {
            replica.setOwnerAccountId(destination.account());
            replica.setAcl(null);
            changes.remove(Change.ACL);
        } else {
            replica.setOwnerAccountId(S3Service.effectiveObjectOwnerAccount(version, source.account(),
                    source.bucket().isObjectOwnershipEnforced()));
        }
        boolean exists = inDestination(destination, () -> s3.updateReplica(destination, replica, changes));
        if (!exists && !task.existing()) {
            copy(task, version, destination, replica, encryption);
        }
    }

    /** The bucket {@code rule} replicates to, if it may take replicas of {@code source}. */
    private S3OwnedBucket destination(S3OwnedBucket source, Rule rule) {
        S3OwnedBucket destination = s3.replicationDestination(source, rule.destination())
                .orElseThrow(() -> new S3ReplicationFailure("DstBucketNotFound", "The bucket does not exist"));
        if (!destination.bucket().isVersioningEnabled()) {
            throw new S3ReplicationFailure("DstBucketUnversioned", "The bucket has versioning suspended");
        }
        if (source.bucket().isObjectLockEnabled() && !destination.bucket().isObjectLockEnabled()) {
            throw new S3ReplicationFailure("DstBucketObjectLockConfigMissing",
                    "The source bucket has Object Lock and the destination bucket has not");
        }
        if (!source.account().equals(destination.account())
                && "Requester".equals(destination.bucket().getRequestPaymentPayer())) {
            throw new S3ReplicationFailure("DstPutObjectNotPermitted",
                    "The bucket of another account is a Requester Pays bucket");
        }
        return destination;
    }

    /** {@code version} as {@code destination} gets it before its rule changes anything: same ID, times and metadata. */
    private static S3Object replicaOf(S3Object version, S3OwnedBucket destination) {
        S3Object replica = new S3Object(version);
        replica.setBucketName(destination.name());
        replica.setReplicationStatus(REPLICA);
        replica.setDataGeneration(version.getVersionId());
        replica.setRestoreCompletionAt(null);
        replica.setRestoreExpiryAt(null);
        replica.setRestoreTier(null);
        return replica;
    }

    /**
     * The encryption a replica gets, with no algorithm where the source object's customer-provided key encrypts it. An
     * unencrypted object is encrypted as the destination bucket does by default, as is a file of an S3 Tables table,
     * any other as it is in the source.
     */
    private S3ObjectEncryption encryptionOf(S3Object version, S3OwnedBucket destination, Rule rule) {
        String algorithm = version.getServerSideEncryption();
        if (version.getSseCustomerAlgorithm() != null) {
            return new S3ObjectEncryption(null, null);
        }
        if (algorithm == null || s3.holdsAnotherServicesData(destination.name())) {
            return S3ObjectEncryption.fromConfiguration(s3.encryptionConfigurationOf(destination.bucket()));
        }
        if (!S3ReplicationConfiguration.isKmsEncrypted(version)) {
            return new S3ObjectEncryption(algorithm, null);
        }
        String key = rule.destination().useSourceMultiRegionKey()
                && isMultiRegionKey(version.getSseKmsKeyId())
                ? inRegion(version.getSseKmsKeyId(), destination.region()) : rule.destination().replicaKmsKeyId();
        if (key == null) {
            throw new S3ReplicationFailure("DstKmsKeyNotSpecified",
                    "The rule gives no KMS key for an object encrypted with a single-Region key");
        }
        return new S3ObjectEncryption(algorithm, key);
    }

    private static boolean isMultiRegionKey(String key) {
        return AwsArnUtils.looksLikeArn(key)
                && AwsArnUtils.parse(key).resource().startsWith(KmsResourceType.KEY.resource("mrk-"));
    }

    private static String inRegion(String keyArn, String region) {
        AwsArnUtils.Arn key = AwsArnUtils.parse(keyArn);
        return new AwsArnUtils.Arn(key.partition(), key.service(), region, key.accountId(), key.resource()).toString();
    }

    private void copy(Task task, S3Object version, S3OwnedBucket destination, S3Object replica,
                      S3ObjectEncryption encryption) {
        S3OwnedBucket source = task.source();
        boolean kmsSource = S3ReplicationConfiguration.isKmsEncrypted(version);
        replica.setServerSideEncryption(encryption.algorithm());
        replica.setSseKmsKeyId(null);
        replica.setKmsEnvelope(null);
        replica.setSseKmsEncryptionContext(null);
        replica.setBucketKeyEnabled(s3.usesBucketKey(destination.bucket(), encryption,
                version.isBucketKeyEnabled() ? Boolean.TRUE : null));
        if (!S3ReplicationConfiguration.isKmsEncrypted(replica)) {
            inDestination(destination, () -> {
                s3.storeReplica(source, version, destination, replica, null);
                return null;
            });
            return;
        }
        // Only aws:kms bodies are stored encrypted. Dual-layer encryption needs the same permissions.
        boolean storedEncrypted = "aws:kms".equals(encryption.algorithm());
        if (kmsSource && !storedEncrypted) {
            withKms("Src", () -> {
                kms.authorizeReplicaRead(source.name(), version.getKey(), version.getSseKmsKeyId(), source.region(),
                        task.role());
                return null;
            });
        }
        try (S3KmsEncryption.Material material = withKms("Dst", () -> kms.generateReplica(destination.name(),
                version.getKey(), encryption.kmsKeyId(), destination.region(), replica.isBucketKeyEnabled(),
                kmsSource, task.role()))) {
            replica.setSseKmsKeyId(material.envelope().keyArn());
            replica.setKmsEnvelope(storedEncrypted ? material.envelope() : null);
            UnaryOperator<InputStream> reencryption = body -> kms.encrypt(!kmsSource ? body
                    : withKms("Src", () -> kms.decryptForReplica(body, version.getKmsEnvelope(), version.getSize(),
                            task.role())), material);
            inDestination(destination, () -> {
                s3.storeReplica(source, version, destination, replica, storedEncrypted ? reencryption : null);
                return null;
            });
        }
    }

    /** Gives what KMS refuses the failure reason S3 has for it; {@code side} is {@code Src} or {@code Dst}. */
    private static <T> T withKms(String side, Supplier<T> operation) {
        try {
            return operation.get();
        } catch (AwsException e) {
            String reason = switch (e.getErrorCode()) {
                case "AccessDenied" -> "Dst".equals(side) ? "DstPutObjectNotPermitted" : "SrcGetObjectNotPermitted";
                case "KMS.NotFoundException" -> "Dst".equals(side) ? "DstKmsKeyNotFound" : "SrcKmsKeyInvalidState";
                default -> side + "KmsKeyInvalidState";
            };
            throw new S3ReplicationFailure(reason, e.getMessage());
        }
    }

    private static <T> T inDestination(S3OwnedBucket destination, Supplier<T> operation) {
        return RequestScopes.callAsService(destination.account(), destination.region(), operation);
    }

    @Override
    public String startupHookName() {
        return "S3 replication";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STREAM_CONSUMERS + 60;
    }

    /** Takes up what was {@link #PENDING} when Floci stopped, on a worker: a start does not wait for it. */
    @Override
    public void onStartup() {
        workers.getFirst().execute(() -> {
            try {
                RequestScopes.runInScope(() -> s3.pendingReplications()
                        .forEach(pending -> replicate(pending.bucket(), pending.version())));
            } catch (RuntimeException e) {
                LOG.error("Could not take up the pending S3 replications", e);
            }
        });
    }

    @Override
    public String shutdownHookName() {
        return "S3 replication";
    }

    // Before storage is flushed, so the replicas written last are persisted with everything else.
    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 70;
    }

    /** What is not replicated by now stays {@link #PENDING}, for the next start. */
    @Override
    public void onShutdown() {
        stopping = true;
        workers.forEach(worker -> {
            worker.getQueue().clear();
            worker.shutdown();
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STOP_WAIT_SECONDS);
        try {
            for (ThreadPoolExecutor worker : workers) {
                worker.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        workers.forEach(ThreadPoolExecutor::shutdownNow);
    }
}
