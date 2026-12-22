package io.floci.aws.core.storage;

/** Worker ownership for backends registered with the shared storage factory. */
interface StorageWorkerLifecycle {

    /** Stops workers and closes journals without taking a snapshot or checkpoint. */
    boolean stopWorkers();

    boolean workersStopped();

    void shutdown();
}
