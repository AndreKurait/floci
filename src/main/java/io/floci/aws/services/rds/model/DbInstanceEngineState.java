package io.floci.aws.services.rds.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * What a DB instance has of {@link DbInstanceEngineOptions}: its server collation and time zone, null where it was
 * created without them, whether its log has a volume of its own, its processor features, null where it has those of its
 * class, and its additional storage volumes.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DbInstanceEngineState(String characterSetName,
                                    String timezone,
                                    boolean dedicatedLogVolume,
                                    ProcessorFeatures processorFeatures,
                                    List<AdditionalStorageVolume> additionalStorageVolumes) {

    public static final DbInstanceEngineState NONE = new DbInstanceEngineState(null, null, false, null, List.of());

    public DbInstanceEngineState {
        additionalStorageVolumes = additionalStorageVolumes == null ? List.of() : List.copyOf(additionalStorageVolumes);
    }
}
