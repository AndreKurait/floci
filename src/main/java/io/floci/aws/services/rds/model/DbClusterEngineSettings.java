package io.floci.aws.services.rds.model;

import io.floci.aws.core.common.AwsException;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Set;

/**
 * The storage, network, lifecycle, backtrack and write forwarding members of a CreateDBCluster or
 * ModifyDBCluster request that a cluster stores and returns as given. A null member is one the request
 * left out: it is stored as left out on create and unchanged on modify.
 */
@RegisterForReflection
public record DbClusterEngineSettings(String storageType,
                                      String networkType,
                                      String engineLifecycleSupport,
                                      Boolean autoMinorVersionUpgrade,
                                      Long backtrackWindow,
                                      Integer allocatedStorage,
                                      Integer iops,
                                      String dbClusterInstanceClass,
                                      Boolean localWriteForwarding,
                                      Boolean globalWriteForwarding) {

    public static final DbClusterEngineSettings NONE =
            new DbClusterEngineSettings(null, null, null, null, null, null, null, null);

    public static final long MAX_BACKTRACK_WINDOW = 259200;

    private static final Set<String> AURORA_STORAGE_TYPES = Set.of("aurora", "aurora-iopt1");
    private static final Set<String> MULTI_AZ_STORAGE_TYPES = Set.of("io1", "io2", "gp3");
    private static final Set<String> ALL_STORAGE_TYPES = Set.of("aurora", "aurora-iopt1", "io1", "io2", "gp3");
    private static final Set<String> NETWORK_TYPES = Set.of("IPV4", "DUAL");
    private static final Set<String> BACKTRACK_ENGINES = Set.of("aurora", "aurora-mysql");

    /** Settings that say nothing about write forwarding. */
    public DbClusterEngineSettings(String storageType, String networkType, String engineLifecycleSupport,
                                   Boolean autoMinorVersionUpgrade, Long backtrackWindow, Integer allocatedStorage,
                                   Integer iops, String dbClusterInstanceClass) {
        this(storageType, networkType, engineLifecycleSupport, autoMinorVersionUpgrade, backtrackWindow,
                allocatedStorage, iops, dbClusterInstanceClass, null, null);
    }

    public DbClusterEngineSettings withLocalWriteForwarding(Boolean forwarding) {
        return new DbClusterEngineSettings(storageType, networkType, engineLifecycleSupport, autoMinorVersionUpgrade,
                backtrackWindow, allocatedStorage, iops, dbClusterInstanceClass, forwarding, globalWriteForwarding);
    }

    /** The settings for a cluster whose move sets the network type itself. */
    public DbClusterEngineSettings withoutNetworkType() {
        return new DbClusterEngineSettings(storageType, null, engineLifecycleSupport, autoMinorVersionUpgrade,
                backtrackWindow, allocatedStorage, iops, dbClusterInstanceClass, localWriteForwarding,
                globalWriteForwarding);
    }

    public boolean isEmpty() {
        return this.equals(NONE);
    }

    /**
     * The checks the members get for a cluster of {@code engine}, before any is stored: the storage
     * type is one of the engine family's (Aurora's two, or a Multi-AZ DB cluster's three), the
     * network type and the engine lifecycle support are among their values, the backtrack window is
     * within 0 to 72 hours in seconds and only Aurora MySQL takes one, only Aurora forwards writes, and
     * the sizes are positive.
     */
    public void validate(String engine) {
        if (storageType != null) {
            Set<String> valid = engine == null ? ALL_STORAGE_TYPES
                    : isAurora(engine) ? AURORA_STORAGE_TYPES : MULTI_AZ_STORAGE_TYPES;
            if (!valid.contains(storageType)) {
                throw new AwsException("InvalidParameterValue",
                        "Invalid storage type: " + storageType + " for engine " + engine
                                + ". Valid values are " + String.join(", ", sorted(valid)) + ".", 400);
            }
        }
        if (networkType != null && !NETWORK_TYPES.contains(networkType)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid network type: " + networkType + ". Valid values are DUAL, IPV4.", 400);
        }
        DbInstanceSettings.requireValidEngineLifecycleSupport(engineLifecycleSupport);
        if (backtrackWindow != null) {
            if (backtrackWindow < 0 || backtrackWindow > MAX_BACKTRACK_WINDOW) {
                throw new AwsException("InvalidParameterValue",
                        "BacktrackWindow must be between 0 and " + MAX_BACKTRACK_WINDOW + ".", 400);
            }
            if (backtrackWindow > 0 && engine != null && !BACKTRACK_ENGINES.contains(engine)) {
                throw new AwsException("InvalidParameterCombination",
                        "Backtrack is not supported for engine " + engine + ".", 400);
            }
        }
        requireAurora("EnableLocalWriteForwarding", localWriteForwarding, engine);
        requireAurora("EnableGlobalWriteForwarding", globalWriteForwarding, engine);
        requirePositive("AllocatedStorage", allocatedStorage);
        requirePositive("Iops", iops);
    }

    /** Stores the members this request carries on {@code cluster}; the others stay as they are. */
    public void applyTo(DbCluster cluster) {
        if (storageType != null) {
            cluster.setStorageType(storageType);
        }
        if (networkType != null) {
            cluster.setNetworkType(networkType);
        }
        if (engineLifecycleSupport != null) {
            cluster.setEngineLifecycleSupport(engineLifecycleSupport);
        }
        if (autoMinorVersionUpgrade != null) {
            cluster.setAutoMinorVersionUpgrade(autoMinorVersionUpgrade);
        }
        if (backtrackWindow != null) {
            cluster.setBacktrackWindow(backtrackWindow);
        }
        if (allocatedStorage != null) {
            cluster.setAllocatedStorage(allocatedStorage);
        }
        if (iops != null) {
            cluster.setIops(iops);
        }
        if (dbClusterInstanceClass != null) {
            cluster.setDbClusterInstanceClass(dbClusterInstanceClass);
        }
        if (localWriteForwarding != null) {
            cluster.setLocalWriteForwarding(localWriteForwarding);
        }
        if (globalWriteForwarding != null) {
            cluster.setGlobalWriteForwarding(globalWriteForwarding);
        }
    }

    private static boolean isAurora(String engine) {
        return engine != null && engine.startsWith("aurora");
    }

    private static void requireAurora(String name, Boolean value, String engine) {
        if (Boolean.TRUE.equals(value) && engine != null && !isAurora(engine)) {
            throw new AwsException("InvalidParameterCombination",
                    name + " is not supported for engine " + engine + ".", 400);
        }
    }

    private static void requirePositive(String name, Integer value) {
        if (value != null && value < 1) {
            throw new AwsException("InvalidParameterValue", name + " must be a positive integer.", 400);
        }
    }

    private static List<String> sorted(Set<String> values) {
        return values.stream().sorted().toList();
    }
}
