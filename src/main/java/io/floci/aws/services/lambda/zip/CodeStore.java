package io.floci.aws.services.lambda.zip;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.OwnMounts;
import io.floci.aws.core.storage.MemoryRunDirectory;
import io.floci.core.storage.StorageSettings;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Manages on-disk locations of extracted Lambda function code.
 * Each function gets its own path under
 * {@code <root>/<accountId>/@regions/<region>/}, mirroring the account- and
 * region-scoped Lambda namespace. The root is the code path or, while the functions' records
 * are in memory, this run's own directory in it ({@link MemoryRunDirectory}). The reserved
 * namespace marker is intentional: it keeps this layout disjoint from the preceding
 * account/name layout, including when a legacy function is named like a region.
 *
 * <p>The files of a package are in one directory under {@code <root>/<accountId>/@packages/}, however many functions
 * and versions have it: the path of each is a symbolic link to that directory. Another function or version costs one
 * link then, and the directory goes with the last of them. Floci changes no package once it is unpacked. A function that
 * an earlier version of Floci deployed has its files at its path itself, as has one on a filesystem without symbolic
 * links.
 */
@ApplicationScoped
public class CodeStore implements AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(CodeStore.class);

    /**
     * Separates a function's versions directory from any function's own code directory. Deliberately
     * outside {@link #sanitizeName}'s output character set, so the two namespaces cannot overlap.
     */
    private static final String VERSIONS_DIR_SUFFIX = "@versions";

    /** Namespace marker keeps the new layout disjoint from the preceding account/name layout. */
    private static final String REGIONS_DIR = "@regions";

    private static final String PACKAGES_DIR = "@packages";

    /** Holds the content of layer versions, in {@code <account>/<region>/<layer>/<version>}. */
    public static final String LAYERS_DIR = "layers";

    /** Writes the files of a package into a directory that does not exist yet. */
    @FunctionalInterface
    public interface Unpacking {
        void into(Path directory) throws IOException;
    }

    /** Deletes a link, or puts another one in its place. */
    @FunctionalInterface
    private interface LinkChange {
        void apply(Path link) throws IOException;
    }

    /** The files of a function or version while they are read, which ends when this is closed. */
    public record Held(Path directory, Runnable whenClosed) implements AutoCloseable {
        @Override
        public void close() {
            whenClosed.run();
        }
    }

    /** How long ago somebody last began a package that is not whole before nobody is at it any more. */
    private static final Duration ABANDONED = Duration.ofHours(1);

    private final Path codePath;
    /** Whether the functions' records are in memory, so that their code does not go to what another run kept. */
    private final boolean inMemory;
    /**
     * Where each account's packages stay, named by their digest, also when nobody has them any more. Null when each
     * deployment unpacks its package into a directory of its own, which goes with the last function that has it. Several
     * running Flocis can have the same directory here, which none can for {@link #baseDir()}.
     */
    private final Path keptDir;
    private final OwnMounts mounts;
    /**
     * How many functions and versions lead to each package. Guarded by itself, as every change of a link is. Those of an
     * earlier run are missing until one of them is needed ({@link #usersOf}).
     */
    private final Map<Path, Integer> users = new HashMap<>();
    /** The directories of the accounts whose packages of an earlier run are among the {@link #users}. */
    private final Set<Path> countedAccounts = new HashSet<>();
    /** How often each package is held now. Guarded by {@link #users}, as {@link #unused} is. */
    private final Map<Path, Integer> holds = new HashMap<>();
    /** The packages nobody has any more, which stay until the last one who holds them is done. */
    private final Set<Path> unused = new HashSet<>();

    @Inject
    public CodeStore(EmulatorConfig config, OwnMounts mounts, ServiceConfigAccess serviceConfigAccess) {
        this(Path.of(config.services().lambda().codePath()),
                config.services().lambda().packagesPath().map(Path::of).orElse(null), mounts,
                StorageSettings.MEMORY.equals(serviceConfigAccess.storageMode("lambda")));
    }

    public CodeStore(Path baseDir) {
        this(baseDir, null, null);
    }

    public CodeStore(Path baseDir, Path keptDir, OwnMounts mounts) {
        this(baseDir, keptDir, mounts, false);
    }

    CodeStore(Path codePath, Path keptDir, OwnMounts mounts, boolean inMemory) {
        this.codePath = codePath;
        this.inMemory = inMemory;
        this.keptDir = keptDir == null ? null : keptDir.toAbsolutePath().normalize();
        this.mounts = mounts;
    }

    private Path baseDir() {
        return MemoryRunDirectory.of(codePath, inMemory);
    }

    /**
     * Deletes what deployments left that an earlier run ended in the middle of: a package's ZIP, a part of its files, or
     * a link that was not in place yet. Runs before the first deployment. A package that was moved aside stays, as it
     * may be the only one its function has ({@link ZipExtractor#install}).
     */
    void deleteUnfinished(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) StartupEvent ignored) {
        MemoryRunDirectory.existing(codePath, inMemory).ifPresent(this::deleteUnfinished);
        if (keptDir != null) {
            FileTime abandoned = FileTime.from(Instant.now().minus(ABANDONED));
            entries(keptDir).forEach(account -> deleteStaged(account, path -> changedBefore(path, abandoned)));
        }
    }

    private void deleteUnfinished(Path baseDir) {
        for (Path account : entries(baseDir)) {
            deleteStaged(account.resolve(PACKAGES_DIR));
            for (Path region : entries(account.resolve(REGIONS_DIR))) {
                deleteStaged(region);
                entries(region).stream().filter(path -> path.toString().endsWith(VERSIONS_DIR_SUFFIX))
                        .forEach(this::deleteStaged);
            }
        }
        Path layers = baseDir.resolve(LAYERS_DIR);
        deleteStaged(layers);
        for (Path account : entries(layers)) {
            for (Path region : entries(account)) {
                entries(region).forEach(this::deleteStaged);
            }
        }
    }

    /** False also for a package that another Floci has finished meanwhile, and so given its name. */
    private static boolean changedBefore(Path path, FileTime time) {
        try {
            return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).compareTo(time) < 0;
        } catch (IOException e) {
            return false;
        }
    }

    private void deleteStaged(Path directory) {
        deleteStaged(directory, path -> true);
    }

    private void deleteStaged(Path directory, Predicate<Path> unfinished) {
        for (Path path : entries(directory)) {
            String name = path.getFileName().toString();
            if (name.contains(ZipExtractor.STAGING) && unfinished.test(path)) {
                LOG.infov("Deleting {0}, which a deployment of an earlier run did not finish", path);
                deleteDirectory(path, name);
            }
        }
    }

    public Path getCodePath(String accountId, String region, String functionName) {
        return baseDir().resolve(sanitizeName(accountId))
                .resolve(REGIONS_DIR)
                .resolve(sanitizeName(region))
                .resolve(sanitizeName(functionName));
    }

    /**
     * The pre-account-scoped path a function's code would have extracted to before this class
     * added an account segment. Retained so {@link #delete} and code re-extraction can reclaim a
     * directory left behind by a function created before that migration.
     */
    public Path getLegacyCodePath(String functionName) {
        return baseDir().resolve(sanitizeName(functionName));
    }

    /**
     * Where a function's published-version code lives: one directory, holding a subdirectory per
     * published version.
     *
     * <p>A sibling of the {@code $LATEST} directory rather than a child of it. Extraction replaces
     * {@link #getCodePath}'s directory wholesale, so anything nested inside would be deleted on the
     * next deploy, which is the very thing a version's copy exists to survive.
     *
     * <p>The {@link #VERSIONS_DIR_SUFFIX} is what keeps that sibling from colliding with a real
     * function. {@link #sanitizeName} maps every name into {@code [a-zA-Z0-9_.-]}, so no function
     * can produce a directory name containing {@code @}, whatever it is called. A plainer
     * {@code <name>.v<n>} sibling carried no such guarantee, because a dot is an accepted character
     * in a function name: {@code LambdaArnUtils} validates against {@code [a-zA-Z0-9-_.]+}, which is
     * wider than the live service (issue #3238). So a function genuinely named {@code foo.v1} owns
     * the exact directory {@code foo}'s version 1 would otherwise claim, and deleting either one
     * silently corrupts the other.
     */
    public Path getVersionsPath(String accountId, String region, String functionName) {
        return baseDir().resolve(sanitizeName(accountId))
                .resolve(REGIONS_DIR)
                .resolve(sanitizeName(region))
                .resolve(sanitizeName(functionName) + VERSIONS_DIR_SUFFIX);
    }

    /** The path one published version has the code at. */
    public Path getVersionCodePath(String accountId, String region, String functionName, String version) {
        return getVersionsPath(accountId, region, functionName).resolve(sanitizeName(version));
    }

    /**
     * Unpacks a package and leads {@code codePath} to it, in place of what is there. What reads the code meanwhile finds
     * the one or the other there.
     */
    public void deploy(Path codePath, Unpacking unpacking) throws IOException {
        Path target = codePath.toAbsolutePath().normalize();
        Path directory = packagesOf(target).resolve(UUID.randomUUID().toString());
        unpacking.into(directory);
        lead(target, directory);
    }

    /** The package with this base64 SHA-256 that stays for the account {@code codePath} belongs to; null when there is none. */
    Path kept(Path codePath, String sha256) {
        if (keptDir == null || sha256 == null) {
            return null;
        }
        Path directory = keptAt(codePath, sha256);
        return holdsPackage(directory) ? directory : null;
    }

    /**
     * Whether a package is where one stays. An empty directory is none: Docker makes one when a function's container is
     * made while another Floci removes its package.
     */
    private static boolean holdsPackage(Path directory) {
        return !entries(directory).isEmpty();
    }

    private Path keptAt(Path codePath, String sha256) {
        return packagesOf(codePath.toAbsolutePath().normalize())
                .resolve(HexFormat.of().formatHex(Base64.getDecoder().decode(sha256)));
    }

    /**
     * As {@link #deploy(Path, Unpacking)}, for a package with this base64 SHA-256, which stays where packages stay at
     * all. It has its name only once it is whole.
     */
    void deploy(Path codePath, String sha256, Unpacking unpacking) throws IOException {
        if (keptDir == null || sha256 == null) {
            deploy(codePath, unpacking);
            return;
        }
        Path directory = keptAt(codePath, sha256);
        Path staged = directory.resolveSibling(ZipExtractor.STAGING + UUID.randomUUID());
        try {
            unpacking.into(staged);
            Files.move(staged, directory, StandardCopyOption.ATOMIC_MOVE);
        } catch (FileSystemException e) {
            if (!holdsPackage(directory)) {
                throw e;
            }
            LOG.debugv("The package at {0} was unpacked by another deployment meanwhile", directory);
        } finally {
            FileTrees.delete(staged);
        }
        lead(codePath.toAbsolutePath().normalize(), directory);
    }

    /** Leads {@code target} to the package that was just unpacked into {@code directory}. */
    private void lead(Path target, Path directory) throws IOException {
        synchronized (users) {
            // This deployment, so that the package goes when it fails.
            users.put(directory, 1);
        }
        try {
            Path link;
            try {
                link = link(directory, target);
            } catch (UnsupportedOperationException | FileSystemException e) {
                LOG.debugv("{0} has its files itself, as it cannot be a symbolic link: {1}", target, e.getMessage());
                if (stays(directory)) {
                    FileTrees.copy(directory, target);
                } else {
                    ZipExtractor.install(directory, target);
                }
                return;
            }
            install(link, target);
        } finally {
            release(directory);
        }
    }

    /**
     * A further link to the package in {@code directory}, which lies beside {@code codePath} until {@link #install} puts
     * it there. Null when nobody has the package any more.
     */
    Path link(Path directory, Path codePath) throws IOException {
        Path target = codePath.toAbsolutePath().normalize();
        Files.createDirectories(target.getParent());
        Path link = target.resolveSibling(target.getFileName() + ZipExtractor.STAGING + UUID.randomUUID());
        synchronized (users) {
            int before = usersOf(directory);
            if (before == 0) {
                return null;
            }
            createLink(link, link.getParent().relativize(directory));
            users.put(directory, before + 1);
        }
        return link;
    }

    /** Package-private so that a test can stand in for a filesystem without symbolic links. */
    void createLink(Path link, Path directory) throws IOException {
        Files.createSymbolicLink(link, directory);
    }

    /** Puts {@code link} at {@code codePath}. The package that was there goes unless somebody else has it. */
    void install(Path link, Path codePath) throws IOException {
        Path target = codePath.toAbsolutePath().normalize();
        try {
            if (!change(target, previous -> replace(previous, link))) {
                ZipExtractor.install(link, target);
            }
        } finally {
            discard(link);
        }
    }

    /** Deletes a link that is not in place. */
    void discard(Path link) {
        deleteDirectory(link, link.getFileName().toString());
    }

    /**
     * The files {@code codePath} leads to now. Their package stays until this is closed, also when the last function that
     * has it is deleted or gets another one meanwhile. Files that are at {@code codePath} itself are not kept: the next
     * deployment puts others in their place.
     */
    public Held hold(Path codePath) throws IOException {
        synchronized (users) {
            Path files = codePath.toRealPath();
            Path directory = packageAt(codePath);
            if (directory == null) {
                return new Held(files, () -> { });
            }
            holds.merge(directory, 1, Integer::sum);
            return new Held(files, () -> endHold(directory));
        }
    }

    private void endHold(Path directory) {
        synchronized (users) {
            Integer others = holds.computeIfPresent(directory, (held, times) -> times == 1 ? null : times - 1);
            if (others != null || !unused.remove(directory)) {
                return;
            }
        }
        deletePackage(directory);
    }

    /** The directory of the package that {@code codePath} leads to, or null when the files are there itself, or none. */
    Path packageAt(Path codePath) throws IOException {
        Path path = codePath.toAbsolutePath().normalize();
        if (!Files.isSymbolicLink(path)) {
            return null;
        }
        try {
            Path directory = path.resolveSibling(Files.readSymbolicLink(path)).normalize();
            return packagesOf(path).equals(directory.getParent()) ? directory : null;
        } catch (NoSuchFileException deletedMeanwhile) {
            return null;
        }
    }

    /** Where the packages of the account are that {@code codePath} belongs to. */
    private Path packagesOf(Path codePath) {
        Path base = baseDir().toAbsolutePath().normalize();
        Path account = base.relativize(codePath).getName(0);
        return keptDir == null ? base.resolve(account).resolve(PACKAGES_DIR) : keptDir.resolve(account);
    }

    /** Whether {@code directory}, a package's, stays whoever has it. */
    private boolean stays(Path directory) {
        return keptDir != null && directory.startsWith(keptDir);
    }

    /**
     * Where a container finds the package in {@code directory} on the Docker host, to mount it read-only. Only a package
     * that stays can be mounted: a running container would lose the files of another one with the last function that has
     * it.
     */
    public Optional<String> mountable(Path directory) {
        return stays(directory) ? mounts.onHost(directory) : Optional.empty();
    }

    private static void replace(Path previous, Path link) throws IOException {
        try {
            Files.move(link, previous, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(link, previous, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Changes the link at {@code path}, and deletes the package it led to unless somebody else has it. False without a link. */
    private boolean change(Path path, LinkChange change) throws IOException {
        Path directory;
        synchronized (users) {
            directory = packageAt(path);
            if (directory == null) {
                return false;
            }
            // Counted while the link is still there.
            users.put(directory, usersOf(directory));
            change.apply(path);
        }
        release(directory);
        return true;
    }

    /** Takes one user from a package, and deletes it with the last one, or leaves that to the last one who holds it. */
    private void release(Path directory) {
        if (stays(directory)) {
            return;
        }
        synchronized (users) {
            if (users.merge(directory, -1, Integer::sum) > 0) {
                return;
            }
            // Nobody gets a link to it from now on.
            users.remove(directory);
            if (holds.containsKey(directory)) {
                unused.add(directory);
                return;
            }
        }
        deletePackage(directory);
    }

    private static void deletePackage(Path directory) {
        try {
            FileTrees.delete(directory);
        } catch (IOException e) {
            LOG.warnv("Could not delete the package at {0}, which no function has any more: {1}", directory, e.getMessage());
        }
    }

    /** How many functions and versions lead to a package, 0 when it is gone. Called with {@link #users} locked. */
    private int usersOf(Path directory) throws IOException {
        if (stays(directory)) {
            return holdsPackage(directory) ? 1 : 0;
        }
        Path account = directory.getParent().getParent();
        if (!users.containsKey(directory) && !countedAccounts.contains(account)) {
            Map<Path, Integer> earlier = new HashMap<>();
            // Three levels: the regions, their functions with the directories for versions, and the versions.
            Files.walkFileTree(account.resolve(REGIONS_DIR), Set.of(), 3, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                    Path linked = packageAt(path);
                    if (linked != null) {
                        earlier.merge(linked, 1, Integer::sum);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path path, IOException e) throws IOException {
                    if (e instanceof NoSuchFileException) {
                        // Files of a function that are at its path itself are deleted meanwhile. No link is.
                        return FileVisitResult.CONTINUE;
                    }
                    throw e;
                }
            });
            earlier.forEach(users::putIfAbsent);
            countedAccounts.add(account);
        }
        return users.getOrDefault(directory, 0);
    }

    /**
     * Gives {@code version} the function's current package, in place of what the version has already. It gets a copy of
     * files that are at the function's path itself. Returns null when there is no code, which is the case for
     * image-backed and hot-reload functions.
     */
    public Path copyForVersion(String accountId, String region, String functionName, String version, Path source)
            throws IOException {
        if (source == null || !Files.isDirectory(source)) {
            return null;
        }
        Path target = getVersionCodePath(accountId, region, functionName, version);
        Path directory = packageAt(source);
        if (directory != null) {
            Path link = link(directory, target);
            if (link == null) {
                return null;
            }
            install(link, target);
            return target;
        }
        deleteDirectory(target, functionName);
        try {
            // A link into the packages of another run is followed, as only its own are shared.
            FileTrees.copy(source.toRealPath(), target);
        } catch (IOException e) {
            deleteDirectory(target, functionName);
            throw e;
        }
        return target;
    }

    /** Removes every published version's code for a function. */
    public void deleteVersions(String accountId, String region, String functionName) {
        Path versions = getVersionsPath(accountId, region, functionName);
        for (Path version : entries(versions)) {
            deleteDirectory(version, functionName);
        }
        deleteDirectory(versions, functionName);
    }

    /**
     * Removes one published version's code, leaving the function's other versions and
     * {@code $LATEST} in place. Deleting a single version otherwise left its package on disk for
     * as long as the data directory lived, so a repeated publish/delete cycle grew without bound.
     */
    public void deleteVersion(String accountId, String region, String functionName, String version) {
        deleteDirectory(getVersionCodePath(accountId, region, functionName, version), functionName);
    }

    public void delete(String accountId, String region, String functionName) {
        deleteDirectory(getCodePath(accountId, region, functionName), functionName);
        deleteVersions(accountId, region, functionName);
    }

    /**
     * Best-effort removal of a function's pre-account-scoped directory. Deliberately NOT called
     * automatically from {@link #delete}: the pre-account-scoped layout gave every account's
     * same-named function the exact same directory, so it is only safe to remove once the caller
     * (see {@code LambdaService}) has confirmed no other account's function still references it.
     */
    public void deleteLegacy(String functionName) {
        deleteDirectory(getLegacyCodePath(functionName), functionName);
    }

    /** Deletes the code of every function and version of the account, also what no record leads to any more. */
    @Override
    public void purgeAccount(String accountId) {
        Path account = baseDir().toAbsolutePath().normalize().resolve(sanitizeName(accountId));
        synchronized (users) {
            users.keySet().removeIf(directory -> directory.startsWith(account));
            countedAccounts.remove(account);
        }
        try {
            FileTrees.delete(account);
            if (keptDir != null) {
                FileTrees.delete(keptDir.resolve(sanitizeName(accountId)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete the function code of account " + accountId, e);
        }
    }

    private void deleteDirectory(Path path, String functionName) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            if (!change(path.toAbsolutePath().normalize(), Files::delete)) {
                FileTrees.delete(path);
            }
            LOG.debugv("Deleted code for function: {0}", functionName);
        } catch (IOException e) {
            LOG.warnv("Failed to delete code directory for {0}: {1}", functionName, e.getMessage());
        }
    }

    public boolean exists(String accountId, String region, String functionName) {
        return !entries(getCodePath(accountId, region, functionName)).isEmpty();
    }

    /** What is in a directory; nothing when there is none. */
    private static List<Path> entries(Path directory) {
        try (Stream<Path> listing = Files.list(directory)) {
            return listing.toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * Replaces disallowed characters, then collapses any segment that consists entirely of dots
     * ({@code "."}, {@code ".."}, ...) to a safe placeholder: dots alone survive the character
     * replacement above but are special path segments that {@link Path#resolve} would otherwise
     * follow outside {@link #baseDir()}.
     */
    private String sanitizeName(String name) {
        String sanitized = name.replaceAll("[^a-zA-Z0-9_\\-.]", "_");
        if (sanitized.isEmpty() || sanitized.chars().allMatch(c -> c == '.')) {
            return "_";
        }
        return sanitized;
    }
}
