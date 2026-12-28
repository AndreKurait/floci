package io.floci.aws.services.rds.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** The storage a restore or a read replica asks for; a null member is one its request left out. */
@RegisterForReflection
public record RequestedStorage(Integer allocatedStorage, String storageType, Integer iops, Integer storageThroughput,
                               Boolean dedicatedLogVolume) {

    public RequestedStorage(Integer allocatedStorage, String storageType, Integer iops, Integer storageThroughput) {
        this(allocatedStorage, storageType, iops, storageThroughput, null);
    }

    public static RequestedStorage ofType(String storageType) {
        return new RequestedStorage(null, storageType, null, null);
    }

    /** The size to allocate: the one asked for, or the source's. */
    public int allocatedStorageOr(int source) {
        return allocatedStorage != null ? allocatedStorage : source;
    }
}
