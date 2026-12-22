package io.floci.aws.core.storage;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.StoreScoping;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Keeps registered backend workers inside the core factory's data-directory ownership boundary. */
final class WorkerAwareStorageFactory extends StorageFactory {

    private final Map<StorageBackend<?, ?>, StorageWorkerLifecycle> workers = new IdentityHashMap<>();

    WorkerAwareStorageFactory(StorageSettings settings, StoreScoping scoping, StoreScoping globalScoping) {
        super(settings, scoping, globalScoping);
    }

    @Override
    public synchronized <B extends StorageBackend<?, ?>> B register(Path path, Supplier<? extends B> supplier,
                                                                    Consumer<? super B> shutdown) {
        AtomicReference<B> created = new AtomicReference<>();
        try {
            return super.register(path, () -> {
                B backend = supplier.get();
                created.set(backend);
                if (backend instanceof StorageWorkerLifecycle lifecycle) {
                    workers.put(backend, lifecycle);
                }
                return backend;
            }, shutdown);
        } catch (RuntimeException | Error failure) {
            if (created.get() instanceof StorageWorkerLifecycle lifecycle) {
                try {
                    if (lifecycle.stopWorkers()) {
                        workers.remove(created.get());
                    } else {
                        failure.addSuppressed(new IllegalStateException(
                                "Storage workers did not stop after a failed registration"));
                    }
                } catch (RuntimeException | Error stopFailure) {
                    if (stopFailure != failure) {
                        failure.addSuppressed(stopFailure);
                    }
                }
            }
            throw failure;
        }
    }

    @Override
    public synchronized void releaseDataDirectory() {
        List<RuntimeException> failures = new ArrayList<>();
        for (StorageWorkerLifecycle lifecycle : workers.values()) {
            try {
                if (!lifecycle.stopWorkers()) {
                    failures.add(new IllegalStateException(
                            "Storage workers did not stop; the data directory remains owned"));
                }
            } catch (RuntimeException failure) {
                failures.add(failure);
            }
        }
        if (!failures.isEmpty()) {
            RuntimeException first = failures.getFirst();
            for (RuntimeException other : failures.subList(1, failures.size())) {
                if (other != first) {
                    first.addSuppressed(other);
                }
            }
            throw first;
        }
        super.releaseDataDirectory();
    }

    @Override
    public synchronized void shutdownAll() {
        super.shutdownAll();
        workers.clear();
    }

    @Override
    public synchronized boolean workersStopped() {
        return super.workersStopped() && workers.values().stream().allMatch(StorageWorkerLifecycle::workersStopped);
    }
}
