package io.floci.aws.services.rds.model;

/** A request's change to one additional storage volume: adds or changes {@code volume}, or deletes it by its name. */
public record StorageVolumeChange(AdditionalStorageVolume volume, boolean deletes) {

    public static StorageVolumeChange deletionOf(String volumeName) {
        return new StorageVolumeChange(new AdditionalStorageVolume(volumeName, null, null, null, null, null), true);
    }
}
