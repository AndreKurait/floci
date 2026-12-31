package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.core.config.ConfigStorageSettings;
import io.floci.core.storage.StorageSettings;

import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * floci-core's {@link StorageSettings}: core's storage keys ({@code floci.storage.*}), with each service's mode and
 * flush interval resolved through {@link ServiceConfigAccess} as the service catalog sets them.
 */
public final class EmulatorStorageSettings extends ConfigStorageSettings {

    /** How the names of the store files start for the services that do not name them after their storage key. */
    private static final Map<String, String> OTHER_FILE_NAMES = Map.of(
            "cw", "cloudwatchmetrics",
            "cwlogs", "cloudwatchlogs",
            "emr-containers", "emrcontainers",
            "emr-serverless", "emrserverless",
            "payment-cryptography", "paymentcryptography");

    private final ServiceConfigAccess serviceConfigAccess;
    private volatile boolean seedsEnded;

    public EmulatorStorageSettings(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess) {
        super(config);
        this.serviceConfigAccess = serviceConfigAccess;
    }

    /** The service's mode as the catalog resolves it, falling back to {@link #mode()} for a key it does not know. */
    @Override
    public Optional<String> serviceMode(String service) {
        return Optional.of(serviceConfigAccess.storageMode(service));
    }

    /** The service's flush interval as the catalog resolves it, 5000 ms for a key it does not know. */
    @Override
    public Optional<Duration> serviceFlushInterval(String service) {
        return Optional.of(Duration.ofMillis(serviceConfigAccess.storageFlushInterval(service)));
    }

    /** Whether a store in memory reads its seed file as it opens. After a reset none does. */
    @Override
    public boolean memoryLoadOnStart() {
        return !seedsEnded && super.memoryLoadOnStart();
    }

    /** Lets the stores that open from now on start empty. The seed files stay for the next start. */
    void endSeeds() {
        seedsEnded = true;
    }

    /**
     * The mode of the service that a file or directory at the top of the data directory belongs to, which the start of
     * its name tells. {@link #mode()} for the services whose names tell nothing: they have no mode of their own.
     */
    String modeOfFile(String name) {
        Map<String, String> modes = new HashMap<>(serviceConfigAccess.storageModes());
        OTHER_FILE_NAMES.forEach((start, service) -> {
            if (modes.containsKey(service)) {
                modes.put(start, modes.get(service));
            }
        });
        // The longest one: "s3tables-table-buckets.json" is not S3's.
        return modes.entrySet().stream()
                .filter(service -> name.startsWith(service.getKey()))
                .max(Comparator.comparingInt(service -> service.getKey().length()))
                .map(Map.Entry::getValue)
                .orElseGet(this::mode);
    }
}
