package io.floci.aws.core.storage;

import io.floci.core.storage.StorageWorkers;

/** A backend of this emulator that the shared storage factory stops: it also has a graceful shutdown of its own. */
interface StorageWorkerLifecycle extends StorageWorkers {

    /** Stops workers after a final write. */
    void shutdown();
}
