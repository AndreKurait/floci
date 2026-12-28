package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.rds.container.RdsServerOptions;
import io.floci.aws.services.rds.model.AdditionalStorageVolume;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceEngineOptions;
import io.floci.aws.services.rds.model.DbInstanceEngineState;
import io.floci.aws.services.rds.model.ProcessorFeatures;
import io.floci.aws.services.rds.model.StorageVolumeChange;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Checks the members of a DB instance that only some engines take, and works out what the instance has of them. */
final class RdsEngineOptions {

    /**
     * What decides which of the members an instance takes, as the request leaves it.
     *
     * @param inCluster whether a DB cluster has its storage, as an Aurora one always does
     */
    record Host(String engine, String engineVersion, String instanceClass, String storageType, boolean inCluster) {

        Host {
            engine = engine == null ? "" : engine.toLowerCase(Locale.ROOT);
        }

        boolean isSqlServer() {
            return engine.startsWith("sqlserver");
        }

        boolean hasProvisionedIops() {
            return RdsEngineOptions.hasProvisionedIops(storageType);
        }
    }

    /**
     * The first version with dedicated log volumes of each branch the user guide names one for
     * (https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_PIOPS.dlv.html).
     */
    private static final Map<String, List<String>> LOG_VOLUME_VERSIONS = Map.of(
            "mariadb", List.of("10.6.7"), "mysql", List.of("8.0.28", "8.4.3"),
            "postgres", List.of("13.10", "14.7", "15.2"));
    /** "With a minimum supported configuration of 4 vCPUs". */
    private static final int LEAST_VCPUS = 4;
    private static final Set<String> VOLUME_NAMES = Set.of("rdsdbdata2", "rdsdbdata3", "rdsdbdata4");
    private static final int SMALLEST_VOLUME_GIB = 20;
    private static final int LARGEST_VOLUME_GIB = 65_536;

    private RdsEngineOptions() {
    }

    /** What a new instance has of the {@code options} it is asked to have. */
    static DbInstanceEngineState ofNew(DbInstanceEngineOptions options, Host host) {
        String timezone = blankToNull(options.timezone());
        if (timezone != null) {
            requireTimeZone(timezone, host);
        }
        // Of the engines here only SQL Server has a character set of its own to choose.
        String collation = host.isSqlServer() ? blankToNull(options.characterSetName()) : null;
        if (collation != null && !RdsSqlServerOptions.collations().containsKey(collation)) {
            throw invalidValue("Invalid character set name: " + collation + ".");
        }
        boolean logVolume = Boolean.TRUE.equals(options.dedicatedLogVolume());
        if (logVolume) {
            requireLogVolume(host);
        }
        if (options.processorFeatures() != null && options.processorFeatures().size() < 2) {
            throw invalidCombination("ProcessorFeatures needs both " + ProcessorFeatures.CORE_COUNT + " and "
                    + ProcessorFeatures.THREADS_PER_CORE + ".");
        }
        return new DbInstanceEngineState(collation, timezone, logVolume, processorFeatures(options, null, host),
                volumes(options.additionalStorageVolumes(), List.of(), host),
                RdsMasterAuthentication.requested(options.masterUserAuthenticationType(), host.engine()));
    }

    /** What {@code instance} has with {@code options} applied; {@code host} is what the request makes of the rest. */
    static DbInstanceEngineState ofModified(DbInstanceEngineOptions options, DbInstance instance, Host host) {
        DbInstanceEngineState held = instance.getEngineState();
        boolean logVolume = options.dedicatedLogVolume() != null
                ? options.dedicatedLogVolume() : held.dedicatedLogVolume();
        boolean sameStorageType = Objects.equals(host.storageType(), instance.getStorageType());
        if (logVolume && !(held.dedicatedLogVolume() && sameStorageType)) {
            requireLogVolume(host);
        }
        String authentication = RdsMasterAuthentication.requested(options.masterUserAuthenticationType(),
                host.engine());
        boolean chosen = options.processorFeatures() != null
                || Boolean.TRUE.equals(options.useDefaultProcessorFeatures());
        if (held.processorFeatures() != null && !chosen
                && !Objects.equals(host.instanceClass(), instance.getDbInstanceClass())) {
            // "Either specify default processor settings or explicitly specify processor settings at modification"
            throw invalidCombination("Specify ProcessorFeatures or UseDefaultProcessorFeatures to change the class of "
                    + "DB instance " + instance.getDbInstanceIdentifier() + ", which has its own processor features.");
        }
        return new DbInstanceEngineState(held.characterSetName(), held.timezone(), logVolume,
                processorFeatures(options, held.processorFeatures(), host),
                volumes(options.additionalStorageVolumes(), held.additionalStorageVolumes(), host),
                authentication != null ? authentication : held.masterUserAuthenticationType());
    }

    /** Refuses what only SQL Server takes of a restore or read replica, as neither is made of a SQL Server instance. */
    static void refuseOnCopy(DbInstanceEngineOptions asked) {
        String member = asked.processorFeatures() != null ? "ProcessorFeatures"
                : asked.additionalStorageVolumes() != null ? "AdditionalStorageVolumes" : null;
        if (member != null) {
            throw invalidCombination(member + " isn't supported for the engine of the source.");
        }
    }

    /**
     * What the server of {@code instance} is started with: for SQL Server its environment, the collation, with which it
     * makes its system databases on its first start, and the time zone, which it needs on each, and for PostgreSQL how
     * its master user signs in from its first start on.
     */
    static RdsServerOptions serverOptions(DbInstance instance) {
        DbInstanceEngineState state = instance.getEngineState();
        List<String> environment = new ArrayList<>();
        if (state.characterSetName() != null) {
            environment.add("MSSQL_COLLATION=" + state.characterSetName());
        }
        if (state.timezone() != null) {
            environment.add("TZ=" + RdsSqlServerOptions.timeZones().get(state.timezone()));
        }
        return new RdsServerOptions(environment,
                RdsMasterAuthentication.signsInWithIam(state.masterUserAuthenticationType()));
    }

    static boolean hasProvisionedIops(String storageType) {
        return "io1".equals(storageType) || "io2".equals(storageType);
    }

    /** Whether instances of {@code engine} and {@code version} can have a dedicated log volume. */
    static boolean supportsLogVolume(String engine, String version) {
        List<String> firstVersions = LOG_VOLUME_VERSIONS.getOrDefault(engine, List.of());
        // A version such as 15 stands for its latest one.
        if (firstVersions.isEmpty() || version == null || version.isBlank()
                || firstVersions.stream().anyMatch(first -> first.startsWith(version + "."))) {
            return !firstVersions.isEmpty();
        }
        return firstVersions.stream()
                .filter(first -> RdsEngineCatalog.compareVersions(
                        first.substring(0, first.lastIndexOf('.')), version) <= 0)
                .reduce((earlier, later) -> later)
                .filter(first -> RdsEngineCatalog.compareVersions(version, first) >= 0).isPresent();
    }

    /** "You can only add storage volumes on SQL Server Standard Edition (SE), Enterprise Edition (EE)". */
    static boolean supportsAdditionalVolumes(String engine) {
        return "sqlserver-se".equals(engine) || "sqlserver-ee".equals(engine);
    }

    /** Optimize CPU "supports the following editions: Enterprise, Standard, and Web". */
    static boolean supportsProcessorFeatures(String engine) {
        return supportsAdditionalVolumes(engine) || "sqlserver-web".equals(engine);
    }

    private static void requireTimeZone(String timezone, Host host) {
        if (!host.isSqlServer()) {
            throw invalidCombination("The Timezone parameter isn't supported for engine " + host.engine() + ".");
        }
        if (!RdsSqlServerOptions.timeZones().containsKey(timezone)) {
            throw invalidValue("Invalid time zone: " + timezone + ".");
        }
    }

    private static void requireLogVolume(Host host) {
        if (host.inCluster() || !supportsLogVolume(host.engine(), host.engineVersion())) {
            throw invalidCombination("A dedicated log volume isn't supported for engine " + host.engine()
                    + (host.engineVersion() == null ? "" : " version " + host.engineVersion()) + ".");
        }
        if (!host.hasProvisionedIops()) {
            throw invalidCombination("A dedicated log volume needs the storage type io1 or io2.");
        }
    }

    private static ProcessorFeatures processorFeatures(DbInstanceEngineOptions options, ProcessorFeatures held,
                                                       Host host) {
        Map<String, String> asked = options.processorFeatures();
        if (Boolean.TRUE.equals(options.useDefaultProcessorFeatures())) {
            if (asked != null) {
                throw invalidCombination("ProcessorFeatures and UseDefaultProcessorFeatures can't be specified "
                        + "together.");
            }
            return null;
        }
        if (asked == null) {
            return held;
        }
        if (host.inCluster() || !supportsProcessorFeatures(host.engine())) {
            throw invalidCombination("ProcessorFeatures isn't supported for engine " + host.engine() + ".");
        }
        RdsSqlServerOptions.Processor processor = RdsSqlServerOptions.processorOf(host.instanceClass())
                .orElseThrow(() -> invalidCombination("DB instance class " + host.instanceClass()
                        + " doesn't support ProcessorFeatures."));
        for (String name : asked.keySet()) {
            if (!ProcessorFeatures.CORE_COUNT.equals(name) && !ProcessorFeatures.THREADS_PER_CORE.equals(name)) {
                throw invalidValue("Invalid processor feature: " + name + ".");
            }
        }
        int cores = feature(asked, ProcessorFeatures.CORE_COUNT,
                held != null ? held.coreCount() : processor.coreCount());
        int threads = feature(asked, ProcessorFeatures.THREADS_PER_CORE,
                held != null ? held.threadsPerCore() : processor.threadsPerCore());
        if (!processor.validCoreCounts().contains(cores) || threads != processor.threadsPerCore()) {
            throw invalidCombination("DB instance class " + host.instanceClass() + " can't have "
                    + cores + " CPU cores with " + threads + " threads per core.");
        }
        if (cores * threads < LEAST_VCPUS) {
            throw invalidCombination("ProcessorFeatures must give the DB instance " + LEAST_VCPUS
                    + " vCPUs at least, not " + cores * threads + ".");
        }
        return new ProcessorFeatures(cores, threads);
    }

    private static int feature(Map<String, String> asked, String name, int otherwise) {
        String value = asked.get(name);
        if (value == null) {
            return otherwise;
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException notANumber) {
            throw invalidValue("Invalid value for the processor feature " + name + ": " + value + ".");
        }
    }

    private static List<AdditionalStorageVolume> volumes(List<StorageVolumeChange> changes,
                                                         List<AdditionalStorageVolume> held, Host host) {
        if (changes == null || changes.isEmpty()) {
            return held;
        }
        if (host.inCluster() || !supportsAdditionalVolumes(host.engine())) {
            throw invalidCombination("AdditionalStorageVolumes isn't supported for engine " + host.engine() + ".");
        }
        Map<String, AdditionalStorageVolume> volumes = new TreeMap<>();
        held.forEach(volume -> volumes.put(volume.volumeName(), volume));
        Set<String> named = new HashSet<>();
        for (StorageVolumeChange change : changes) {
            String written = change.volume().volumeName();
            String name = written == null ? "" : written.toLowerCase(Locale.ROOT);
            if (!VOLUME_NAMES.contains(name)) {
                throw invalidValue("Invalid name of an additional storage volume: " + written
                        + ". Valid values are rdsdbdata2, rdsdbdata3, rdsdbdata4.");
            }
            if (!named.add(name)) {
                throw invalidCombination("AdditionalStorageVolumes names volume " + name + " more than once.");
            }
            if (!change.deletes()) {
                volumes.put(name, volume(name, change.volume(), volumes.get(name)));
            } else if (volumes.remove(name) == null) {
                throw invalidValue("The DB instance has no additional storage volume " + name + ".");
            }
        }
        return List.copyOf(volumes.values());
    }

    /** The volume {@code asked} makes of {@code held}, or of none; a member it leaves out stays as it is. */
    private static AdditionalStorageVolume volume(String name, AdditionalStorageVolume asked,
                                                  AdditionalStorageVolume held) {
        String type = blankToNull(asked.storageType());
        type = type != null ? type.toLowerCase(Locale.ROOT) : held != null ? held.storageType() : "gp3";
        if (!"gp3".equals(type) && !"io2".equals(type)) {
            throw new AwsException("StorageTypeNotSupported", "Additional storage volume " + name
                    + " can't have the storage type " + type + ". Valid values are gp3 and io2.", 400);
        }
        int size = asked.allocatedStorage() != null ? asked.allocatedStorage()
                : held != null ? held.allocatedStorage() : SMALLEST_VOLUME_GIB;
        if (size < SMALLEST_VOLUME_GIB || size > LARGEST_VOLUME_GIB) {
            throw invalidValue("The size of additional storage volume " + name + " must be from " + SMALLEST_VOLUME_GIB
                    + " to " + LARGEST_VOLUME_GIB + " GiB.");
        }
        if (held != null && size < held.allocatedStorage()) {
            throw invalidCombination("Additional storage volume " + name + " can't be made smaller.");
        }
        if (asked.storageThroughput() != null && !"gp3".equals(type)) {
            throw invalidCombination("StorageThroughput can't be specified for storage type " + type + ".");
        }
        boolean alike = held != null && type.equals(held.storageType());
        Integer iops = asked.iops() != null ? asked.iops() : alike ? held.iops() : null;
        Integer throughput = asked.storageThroughput() != null ? asked.storageThroughput()
                : alike ? held.storageThroughput() : null;
        Integer limit = asked.maxAllocatedStorage() != null ? asked.maxAllocatedStorage()
                : held != null ? held.maxAllocatedStorage() : null;
        if (limit != null && limit < size) {
            throw invalidCombination("The MaxAllocatedStorage of additional storage volume " + name
                    + " must not be less than its AllocatedStorage.");
        }
        return new AdditionalStorageVolume(name, type, size, iops, throughput, limit);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static AwsException invalidValue(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }

    private static AwsException invalidCombination(String message) {
        return new AwsException("InvalidParameterCombination", message, 400);
    }
}
