package io.floci.aws.services.rds.model;

import java.util.List;
import java.util.Map;

/**
 * The members of a DB instance that only some engines take, as a request carries them. A null member is one the request
 * left out: the default on create, unchanged on modify.
 *
 * @param processorFeatures            the features the request gives a value, by name
 * @param masterUserAuthenticationType how the master user of a PostgreSQL instance signs in
 */
public record DbInstanceEngineOptions(String characterSetName,
                                      String timezone,
                                      Boolean dedicatedLogVolume,
                                      Map<String, String> processorFeatures,
                                      Boolean useDefaultProcessorFeatures,
                                      List<StorageVolumeChange> additionalStorageVolumes,
                                      String masterUserAuthenticationType) {

    public static final DbInstanceEngineOptions NONE =
            new DbInstanceEngineOptions(null, null, null, null, null, null, null);

    public static DbInstanceEngineOptions ofLogVolume(boolean dedicatedLogVolume) {
        return new DbInstanceEngineOptions(null, null, dedicatedLogVolume, null, null, null, null);
    }

    public DbInstanceEngineOptions withMasterUserAuthenticationType(String type) {
        return new DbInstanceEngineOptions(characterSetName, timezone, dedicatedLogVolume, processorFeatures,
                useDefaultProcessorFeatures, additionalStorageVolumes, type);
    }
}
