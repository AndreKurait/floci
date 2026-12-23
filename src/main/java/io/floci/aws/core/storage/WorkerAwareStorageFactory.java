package io.floci.aws.core.storage;

import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.StoreScoping;

/** Reports a data directory that stays locked after a release, which the core factory only logs. */
final class WorkerAwareStorageFactory extends StorageFactory {

    WorkerAwareStorageFactory(StorageSettings settings, StoreScoping scoping, StoreScoping globalScoping) {
        super(settings, scoping, globalScoping);
    }

    @Override
    public synchronized void releaseDataDirectory() {
        super.releaseDataDirectory();
        if (!workersStopped()) {
            throw new IllegalStateException("Storage workers did not stop; the data directory remains owned");
        }
    }
}
