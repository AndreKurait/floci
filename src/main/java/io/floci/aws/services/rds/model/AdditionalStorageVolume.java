package io.floci.aws.services.rds.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A storage volume that a DB instance has beside its own. A null member is one that a request left out, and in a stored
 * volume an IOPS, a throughput or a storage limit that it was not given.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AdditionalStorageVolume(String volumeName,
                                      String storageType,
                                      Integer allocatedStorage,
                                      Integer iops,
                                      Integer storageThroughput,
                                      Integer maxAllocatedStorage) {
}
