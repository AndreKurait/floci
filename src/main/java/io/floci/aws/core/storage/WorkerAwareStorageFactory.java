package io.floci.aws.core.storage;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.StoreScoping;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The core factory for the backends of this emulator. It reports a data directory that stays locked after a release,
 * which the core factory only logs, and keeps the files of an open {@link WalStorage} through a reset: the core knows
 * the files of its own WAL backend, and of another one only the path it is registered under.
 */
final class WorkerAwareStorageFactory extends StorageFactory {

    private static final Logger LOG = Logger.getLogger(WorkerAwareStorageFactory.class);

    private final Set<Path> openJournalFiles = new HashSet<>();
    private final UnaryOperator<String> modeOfFile;
    private final Runnable endSeeds;

    WorkerAwareStorageFactory(StorageSettings settings, StoreScoping scoping, StoreScoping globalScoping) {
        super(settings, scoping, globalScoping);
        if (settings instanceof EmulatorStorageSettings emulator) {
            this.modeOfFile = emulator::modeOfFile;
            this.endSeeds = emulator::endSeeds;
        } else {
            this.modeOfFile = name -> settings.mode();
            this.endSeeds = () -> { };
        }
    }

    @Override
    public synchronized <B extends StorageBackend<?, ?>> B register(Path path, Supplier<? extends B> backend,
                                                                    Consumer<? super B> shutdown) {
        B registered = super.register(path, backend, shutdown);
        if (registered instanceof WalStorage<?, ?> wal) {
            openJournalFiles.addAll(wal.files());
        }
        return registered;
    }

    /**
     * What lies in the data directory of a service that keeps its state in memory is not this run's: an earlier run
     * kept it there, or it is a seed. It stays.
     *
     * <p>Without the open journals among the kept files, what is written after the reset is lost at the next start. And
     * the core's search ends at a directory that it may not open, such as a database's or {@code lost+found}. It only
     * passes by one whose parent is kept, so an unopened store beside such a directory stays.
     */
    @Override
    public synchronized void clearAll(Set<Path> preservedPaths) {
        Set<Path> kept = new HashSet<>(preservedPaths);
        kept.addAll(openJournalFiles);
        kept.addAll(filesOfServicesInMemory());
        for (Path closed : closedDirectories(kept)) {
            LOG.warnv("The reset leaves the stores in {0} that nothing has opened: {1} cannot be read",
                    closed.getParent(), closed);
            kept.add(closed.getParent());
        }
        super.clearAll(kept);
    }

    /**
     * A store that opens after a reset is as empty as those that the reset cleared: it reads no memory seed file.
     * {@link #clearAll(Set)} comes through here too, once nothing can refuse it any more.
     */
    @Override
    public synchronized void clearAll() {
        super.clearAll();
        endSeeds.run();
    }

    private Set<Path> filesOfServicesInMemory() {
        Path regional = dataPath().resolve(RegionalStorageDataset.PARENT);
        Set<Path> files = new HashSet<>(ofServicesInMemory(dataPath(), file -> file.getFileName().toString()));
        files.remove(regional);
        files.addAll(ofServicesInMemory(regional, RegionalStorageDataset::storeFile));
        return files;
    }

    private Set<Path> ofServicesInMemory(Path directory, Function<Path, String> storeFile) {
        if (Files.notExists(directory)) {
            return Set.of();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(file -> StorageSettings.MEMORY.equals(modeOfFile.apply(storeFile.apply(file))))
                    .collect(Collectors.toSet());
        } catch (IOException e) {
            throw new StorageException("Failed to search " + directory + " for the files of services in memory", e);
        }
    }

    private Set<Path> closedDirectories(Set<Path> kept) {
        Set<Path> closed = new HashSet<>();
        if (Files.notExists(dataPath())) {
            return closed;
        }
        try {
            // The data directory may be a link, which a search does not follow.
            Path root = dataPath().toRealPath();
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                private Path asConfigured(Path path) {
                    return dataPath().resolve(root.relativize(path));
                }

                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    return kept.contains(asConfigured(directory))
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path path, IOException failure) {
                    if (failure instanceof AccessDeniedException) {
                        closed.add(asConfigured(path));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new StorageException("Failed to search " + dataPath() + " for unopened stores", e);
        }
        return closed;
    }

    @Override
    public synchronized void shutdownAll() {
        super.shutdownAll();
        forgetStoppedJournals();
    }

    @Override
    public synchronized void releaseDataDirectory() {
        super.releaseDataDirectory();
        forgetStoppedJournals();
        if (!workersStopped()) {
            throw new IllegalStateException("Storage workers did not stop; the data directory remains owned");
        }
    }

    private void forgetStoppedJournals() {
        if (workersStopped()) {
            openJournalFiles.clear();
        }
    }
}
