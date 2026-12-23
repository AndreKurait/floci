package io.floci.aws.services.lambda.launcher;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.VolumeRemoval;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.model.LambdaFunction;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The Docker volumes large functions take {@code /var/task} from: one per account, code and runtime image, filled once
 * and mounted read-only by every container that runs that code, whichever function it belongs to.
 *
 * <p>A volume is only used as a whole copy. Each filling has an id of its own, which the volume carries as a label from
 * its creation and a record under the persistent path repeats with whether the filling finished. A volume that a
 * crash left half-filled, that lost its record, or that was removed and made again behind Floci's back does not
 * match, and is replaced.
 *
 * <p>Accounts do not share. A file in a volume shows when it was written there, so a function could tell that
 * another account runs the same code.
 */
final class LambdaCodeVolumes {

    private static final Logger LOG = Logger.getLogger(LambdaCodeVolumes.class);

    /** The label naming the filling a volume was created for. */
    static final String FILLING_LABEL = "io.floci.lambda.code-filling";
    /** How long a volume no function refers to is kept before a sweep may remove it. */
    static final long CLEANUP_GRACE_MS = 60_000L;
    private static final long CLEANUP_GRACE_NANOS = TimeUnit.MILLISECONDS.toNanos(CLEANUP_GRACE_MS);
    private static final String RECORD_DIR = "lambda-codevol-markers";
    private static final String NAMESPACE_LABEL = "floci_namespace";
    private static final Pattern VOLUME_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
    /** How often one launch starts over when its function's code is replaced while it is being copied. */
    private static final int MAX_ATTEMPTS = 3;

    /** Copies the function's code, whose {@link CodeTree#digest} is {@code tree}, into the empty {@code volume}. */
    @FunctionalInterface
    interface Filler {
        void fill(String volume, LambdaFunction fn, String image, String tree);
    }

    /** A whole copy to mount: the volume, and the filling that must be in it. */
    record CodeVolume(String name, String filling) {
    }

    /** What is known of a volume. {@code codeKey} is null for one an earlier version made, which is no longer used. */
    private record Copy(String codeKey, String filling, boolean complete) {
        static final Copy UNUSABLE = new Copy(null, null, false);
    }

    private record Tree(String identity, String digest) {
    }

    private static final class CodeChangedException extends RuntimeException {
        CodeChangedException(LambdaFunction fn, Throwable cause) {
            super("The code of function '" + fn.getFunctionName() + "' changed while it was copied; try again", cause);
        }
    }

    private final EmulatorConfig config;
    private final ContainerLifecycleManager lifecycleManager;
    private final LambdaFunctionStore functionStore;
    private final LongSupplier nanoTime;
    private final Filler filler;

    private final Map<String, Copy> copies = new ConcurrentHashMap<>();
    /** The checks and fillings under way, which later launches of the same code wait for. */
    private final Map<String, CompletableFuture<Optional<String>>> fillings = new ConcurrentHashMap<>();
    /**
     * Launches that were given a volume and have no container on it yet, so Docker would still let it be removed. A
     * count goes up, and a volume is removed, only under the volume's lock.
     */
    private final Map<String, AtomicInteger> reservations = new ConcurrentHashMap<>();
    /** When a sweep first saw no function refer to a volume. */
    private final Map<String, Long> unusedSince = new ConcurrentHashMap<>();
    private final Map<Path, Tree> trees = new ConcurrentHashMap<>();
    /** Never pruned: a second lock object for a name would let two holders in at once. */
    private final Map<Object, Object> locks = new ConcurrentHashMap<>();
    private final Set<String> unusableReported = ConcurrentHashMap.newKeySet();

    LambdaCodeVolumes(EmulatorConfig config, ContainerLifecycleManager lifecycleManager,
                      LambdaFunctionStore functionStore, LongSupplier nanoTime, Filler filler) {
        this.config = config;
        this.lifecycleManager = lifecycleManager;
        this.functionStore = functionStore;
        this.nanoTime = nanoTime;
        this.filler = filler;
    }

    /**
     * The volume holding {@code fn}'s code, filled now if no whole copy exists. Launches of the same code that arrive
     * meanwhile wait for that one filling and share its result; when it fails each of them fails, and the next launch
     * fills it again. The volume is kept until {@link #release}, which the caller owes once its container exists.
     *
     * <p>Null when the volume's name cannot be used: it is held by a volume this Floci did not create, or by one that
     * holds no whole copy and cannot be removed. The caller then copies the code into its own container.
     */
    CodeVolume reserve(LambdaFunction fn, String image) {
        for (int attempt = 1; ; attempt++) {
            String tree = treeOf(fn);
            String volume = name(fn, image, tree);
            synchronized (lockFor(volume)) {
                reservations.computeIfAbsent(volume, name -> new AtomicInteger()).incrementAndGet();
            }
            boolean reserved = false;
            try {
                Optional<String> filling = wholeCopy(volume, fn, image, tree);
                reserved = filling.isPresent();
                return filling.map(id -> new CodeVolume(volume, id)).orElse(null);
            } catch (CodeChangedException e) {
                if (attempt == MAX_ATTEMPTS) {
                    throw e;
                }
            } finally {
                if (!reserved) {
                    release(volume);
                }
            }
        }
    }

    void release(String volume) {
        reservations.computeIfPresent(volume, (name, count) -> count.decrementAndGet() > 0 ? count : null);
    }

    /**
     * Fails unless {@code volume} still holds the filling it was reserved with. Docker makes a missing volume anew, and
     * empty, for a container that names it; once a container has the volume, Docker no longer lets it be removed.
     */
    void requireMounted(CodeVolume volume, LambdaFunction fn) {
        if (!holds(volume.name(), volume.filling())) {
            throw new IllegalStateException("The volume with the code of function '" + fn.getFunctionName()
                    + "' was removed while its container was created; try again");
        }
    }

    private Optional<String> wholeCopy(String volume, LambdaFunction fn, String image, String tree) {
        CompletableFuture<Optional<String>> own = new CompletableFuture<>();
        CompletableFuture<Optional<String>> running = fillings.putIfAbsent(volume, own);
        if (running != null) {
            return await(running, fn);
        }
        try {
            Optional<String> filling = reuseOrFill(volume, fn, image, tree);
            own.complete(filling);
            return filling;
        } catch (RuntimeException | Error e) {
            own.completeExceptionally(e);
            throw e;
        } finally {
            fillings.remove(volume, own);
        }
    }

    private static Optional<String> await(CompletableFuture<Optional<String>> running, LambdaFunction fn) {
        try {
            return running.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the code of function '"
                    + fn.getFunctionName() + "' to be copied", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof CodeChangedException) {
                throw new CodeChangedException(fn, e.getCause());
            }
            Throwable reason = e.getCause();
            while (reason.getCause() != null && reason.getCause() != reason) {
                reason = reason.getCause();
            }
            throw new IllegalStateException("Could not copy the code of function '" + fn.getFunctionName()
                    + "' into its volume: " + reason.getMessage(), e.getCause());
        }
    }

    private Optional<String> reuseOrFill(String volume, LambdaFunction fn, String image, String tree) {
        Copy known = copies.computeIfAbsent(volume, name -> readRecord(recordPath(name)));
        Optional<Map<String, String>> labels = lifecycleManager.tryVolumeLabels(volume);
        if (labels.isEmpty() && lifecycleManager.tryVolumePresent(volume).orElse(true)) {
            // Not a reason to replace what may be a whole copy.
            throw new IllegalStateException("Docker did not say what code volume " + volume + " holds");
        }
        if (known.complete() && labels.isPresent() && known.filling().equals(labels.get().get(FILLING_LABEL))) {
            return Optional.of(known.filling());
        }
        // Whatever has the name is not a whole copy. It is removed rather than filled up, as a container may use it.
        VolumeRemoval removal = lifecycleManager.removeOwnedVolumeOutcome(volume);
        if (removal != VolumeRemoval.REMOVED) {
            return unusable(volume, fn, removal == VolumeRemoval.KEPT_FOREIGN
                    ? "this Floci did not create it. Remove or rename it to share the code again"
                    : "it holds no whole copy and could not be removed");
        }
        String filling = UUID.randomUUID().toString();
        Copy copy = new Copy(codeKey(fn), filling, false);
        // Recorded before the volume exists, so a volume a crash leaves behind is found and removed.
        remember(volume, copy);
        try {
            lifecycleManager.ensureOwnedVolume(volume, Map.of(FILLING_LABEL, filling));
        } catch (IllegalStateException foreign) {
            forget(volume);
            return unusable(volume, fn, foreign.getMessage());
        }
        if (!holds(volume, filling)) {
            forget(volume);
            return unusable(volume, fn, "another process created it at the same time");
        }
        long started = nanoTime.getAsLong();
        LOG.infov("Copying the code of function {0} into volume {1}", fn.getFunctionName(), volume);
        try {
            filler.fill(volume, fn, image, tree);
            if (!holds(volume, filling)) {
                throw new IllegalStateException("Code volume " + volume + " was removed while it was filled");
            }
        } catch (RuntimeException e) {
            discard(volume, e);
            if (DockerCapacityExceededException.findIn(e) == null && !tree.equals(currentTree(fn))) {
                forgetTree(fn);
                throw new CodeChangedException(fn, e);
            }
            throw e;
        }
        remember(volume, new Copy(copy.codeKey(), filling, true));
        LOG.infov("Filled code volume {0} in {1} ms; every container running this code mounts it", volume,
                TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - started));
        return Optional.of(filling);
    }

    private Optional<String> unusable(String volume, LambdaFunction fn, String reason) {
        if (unusableReported.add(volume)) {
            LOG.warnv("Code volume {0} is not used: {1}. Function {2} takes its code by copy into each container",
                    volume, reason, fn.getFunctionName());
        }
        return Optional.empty();
    }

    private boolean holds(String volume, String filling) {
        return lifecycleManager.tryVolumeLabels(volume)
                .map(labels -> filling.equals(labels.get(FILLING_LABEL))).orElse(false);
    }

    /** A volume that cannot be removed now stays recorded as unfinished, and a sweep removes it. */
    private void discard(String volume, RuntimeException failure) {
        try {
            if (lifecycleManager.removeOwnedVolumeOutcome(volume) == VolumeRemoval.REMOVED) {
                forget(volume);
            }
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /** Offers the volumes of deleted functions' code for removal now, unless another function runs the same code. */
    void retire(List<LambdaFunction> deletedFunctions) {
        if (functionStore == null) {
            return;
        }
        Set<String> deleted = deletedFunctions.stream().map(this::codeKey).collect(Collectors.toSet());
        long due = nanoTime.getAsLong() - CLEANUP_GRACE_NANOS;
        knownCopies().forEach((volume, copy) -> {
            if (deleted.contains(copy.codeKey())) {
                unusedSince.put(volume, due);
            }
        });
        removeUnused();
    }

    /**
     * Removes the volumes whose code no function has had for {@link #CLEANUP_GRACE_MS}, and those that hold no whole
     * copy. Volumes are found by their records, so those of an earlier run are too, and asked for by name: a listing
     * would show other tenants' volumes. Docker refuses to remove one that a container has.
     */
    void removeUnused() {
        // Without the store nothing tells which functions are left.
        if (functionStore == null) {
            return;
        }
        trees.keySet().removeIf(code -> !Files.isDirectory(code));
        Map<String, Copy> known = knownCopies();
        unusedSince.keySet().retainAll(known.keySet());
        if (known.isEmpty()) {
            return;
        }
        Set<String> live;
        try {
            live = functionStore.listAll().stream().map(this::codeKey).collect(Collectors.toSet());
        } catch (RuntimeException e) {
            LOG.warnv("Could not read which functions use the code volumes; none is removed: {0}", e.getMessage());
            return;
        }
        long now = nanoTime.getAsLong();
        known.forEach((volume, copy) -> {
            if (copy.complete() && live.contains(copy.codeKey())) {
                unusedSince.remove(volume);
                return;
            }
            Long since = unusedSince.putIfAbsent(volume, now);
            if (since != null && now - since >= CLEANUP_GRACE_NANOS) {
                remove(volume);
            }
        });
    }

    private void remove(String volume) {
        synchronized (lockFor(volume)) {
            if (reservations.containsKey(volume)) {
                unusedSince.put(volume, nanoTime.getAsLong());
                return;
            }
            try {
                Optional<Map<String, String>> labels = lifecycleManager.tryVolumeLabels(volume);
                boolean otherNamespace = labels.isPresent() && !Objects.equals(labels.get().get(NAMESPACE_LABEL),
                        ContainerStorageHelper.defaultLabels(config).get(NAMESPACE_LABEL));
                if (otherNamespace || lifecycleManager.removeOwnedVolumeOutcome(volume) != VolumeRemoval.FAILED) {
                    forget(volume);
                } else {
                    unusedSince.put(volume, nanoTime.getAsLong());
                }
            } catch (RuntimeException e) {
                LOG.warnv("Could not remove unused code volume {0}; it is tried again: {1}", volume, e.getMessage());
            }
        }
    }

    /** The volume name for {@code fn}'s present code on {@code image}. */
    String name(LambdaFunction fn, String image) {
        return name(fn, image, treeOf(fn));
    }

    /**
     * The name says nothing a function could read about others, since a container sees the name of a volume it mounts.
     * The image is part of it because Docker starts a new volume off with what the image has at the mount point, and
     * the tree is because a package's hash alone does not prove what is in the function's code directory now.
     */
    private String name(LambdaFunction fn, String image, String tree) {
        return ContainerLauncher.codeVolumeNamePrefix(config)
                + Digests.sha256Hex(codeKey(fn) + tree + fn.getArchitectures() + image) + nameSuffix();
    }

    /** Keeps namespaces apart whose names, with their dashes, would spell the same prefix. */
    private String nameSuffix() {
        String namespace = config.docker() == null || config.docker().resourceNamespace() == null
                ? "" : config.docker().resourceNamespace().orElse("").trim();
        return namespace.isEmpty() ? "" : "-" + Digests.sha256Hex(namespace).substring(0, 12);
    }

    /**
     * The account and package a volume was filled for, by which a sweep knows whether a function still refers to it. The
     * hash is the one Floci computed from the package. A function without one shares with no other.
     */
    private String codeKey(LambdaFunction fn) {
        String account = fn.getAccountId() != null && !fn.getAccountId().isBlank() ? fn.getAccountId()
                : AwsArnUtils.accountOrDefault(fn.getFunctionArn(), config.defaultAccountId());
        String sha256 = fn.getCodeSha256();
        String code = sha256 != null && !sha256.isBlank() ? sha256
                : fn.getFunctionArn() + "/" + fn.getFunctionName() + "/" + fn.getLastModified();
        return Digests.sha256Hex(account + "/" + code);
    }

    /** The digest of the function's code directory, read once for all functions whose code path leads there. */
    private String treeOf(LambdaFunction fn) {
        try {
            Path code = CodeTree.of(fn);
            String identity = identity(fn, code);
            Tree known = trees.get(code);
            if (known != null && known.identity().equals(identity)) {
                return known.digest();
            }
            // One reader per directory: many first starts of one function would each read all of it.
            synchronized (lockFor(code)) {
                known = trees.get(code);
                if (known == null || !known.identity().equals(identity)) {
                    long started = nanoTime.getAsLong();
                    CodeTree.Contents contents = CodeTree.contents(code);
                    LOG.infov("Read the code of function {0} in {1} ms: {2} files, {3} MB", fn.getFunctionName(),
                            TimeUnit.NANOSECONDS.toMillis(nanoTime.getAsLong() - started), contents.files(),
                            contents.bytes() / (1024 * 1024));
                    known = new Tree(identity, contents.digest());
                    trees.put(code, known);
                }
                return known.digest();
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not read the code of function '" + fn.getFunctionName() + "': "
                    + e, e);
        }
    }

    /** Reads the function's code directory again at its next start. */
    private void forgetTree(LambdaFunction fn) {
        try {
            trees.remove(CodeTree.of(fn));
        } catch (IOException gone) {
            LOG.debugv("The code of function {0} is gone: {1}", fn.getFunctionName(), gone.getMessage());
        }
    }

    /** A deployment brings a new directory, so its file key and times change with the package. */
    private static String identity(LambdaFunction fn, Path code) throws IOException {
        BasicFileAttributes root = Files.readAttributes(code, BasicFileAttributes.class);
        return fn.getCodeSha256() + "/" + root.fileKey() + "/" + root.creationTime() + "/" + root.lastModifiedTime();
    }

    /** The digest of the code directory as it is now, or null when it cannot be read. */
    private static String currentTree(LambdaFunction fn) {
        try {
            return CodeTree.digest(CodeTree.of(fn));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private Object lockFor(Object key) {
        return locks.computeIfAbsent(key, ignored -> new Object());
    }

    /** Test-only: how many launches hold {@code volume} without a container on it. */
    int reserved(String volume) {
        AtomicInteger count = reservations.get(volume);
        return count == null ? 0 : count.get();
    }

    private Path recordPath(String volume) {
        return Path.of(config.storage().persistentPath(), RECORD_DIR, volume);
    }

    private Map<String, Copy> knownCopies() {
        Map<String, Copy> known = new HashMap<>();
        Path directory = recordPath("x").getParent();
        if (Files.isDirectory(directory)) {
            // Records under another prefix or namespace belong to another Floci, and are left alone.
            String prefix = ContainerLauncher.codeVolumeNamePrefix(config);
            String suffix = nameSuffix();
            try (Stream<Path> records = Files.list(directory)) {
                records.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).forEach(path -> {
                    String volume = path.getFileName().toString();
                    if (volume.startsWith(prefix) && volume.endsWith(suffix) && VOLUME_NAME.matcher(volume).matches()) {
                        known.put(volume, readRecord(path));
                    }
                });
            } catch (IOException | RuntimeException e) {
                LOG.warnv("Could not list the code volume records in {0}: {1}", directory, e.getMessage());
            }
        }
        copies.forEach((volume, copy) -> {
            if (copy != Copy.UNUSABLE) {
                known.put(volume, copy);
            }
        });
        return known;
    }

    private static Copy readRecord(Path path) {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return Copy.UNUSABLE;
        }
        try {
            String[] fields = Files.readString(path).trim().split(" ");
            return fields.length != 3 ? Copy.UNUSABLE : new Copy(fields[2], fields[1], "complete".equals(fields[0]));
        } catch (IOException e) {
            LOG.warnv("Could not read code volume record {0}: {1}", path, e.getMessage());
            return Copy.UNUSABLE;
        }
    }

    private void remember(String volume, Copy copy) {
        copies.put(volume, copy);
        Path path = recordPath(volume);
        try {
            Files.createDirectories(path.getParent());
            Path staged = Files.createTempFile(path.getParent(), volume, ".tmp");
            try {
                Files.writeString(staged, (copy.complete() ? "complete " : "filling ") + copy.filling() + " "
                        + copy.codeKey());
                try {
                    Files.move(staged, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(staged, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(staged);
            }
        } catch (IOException e) {
            // Costs one more copy after a restart, as an older record cannot name this filling.
            LOG.warnv("Could not write code volume record {0}: {1}", path, e.getMessage());
        }
    }

    private void forget(String volume) {
        copies.remove(volume);
        unusedSince.remove(volume);
        try {
            Files.deleteIfExists(recordPath(volume));
        } catch (IOException e) {
            LOG.warnv("Could not delete the record of code volume {0}: {1}", volume, e.getMessage());
        }
    }
}
