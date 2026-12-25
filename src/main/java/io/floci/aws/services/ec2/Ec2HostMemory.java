package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Whether the machine that Floci runs on has memory for more instances. All of them are containers there, so a launch
 * too many ends in swap, or with whatever process the kernel picks. AWS refuses a launch that it has no host for, and
 * with {@code floci.services.ec2.host-memory-reserve-mb} set, Floci refuses one that would leave less than that.
 *
 * <p>The free memory does not show yet what was granted a moment ago. So what an instance still has to take counts as
 * taken: all of it for a place in a Capacity Reservation that no launch has used yet, and for an instance a share that
 * falls to nothing within {@link #GROWS_FOR} of its launch.
 */
final class Ec2HostMemory {

    /** Measured with instances that run a JVM and some agents: two thirds after 30 seconds, nearly all after 60. */
    static final Duration GROWS_FOR = Duration.ofSeconds(45);

    private static final Logger LOG = Logger.getLogger(Ec2HostMemory.class);
    private static final Path MEMINFO = Path.of("/proc/meminfo");

    private final int keepFreeMb;
    private final int instanceMb;
    private final Ec2InstanceTypeCatalog types;
    private final LongSupplier availableMb;
    private final Supplier<Instant> now;
    private final Map<String, Growing> growing = new HashMap<>();

    private record Growing(long mb, Instant since) {
    }

    Ec2HostMemory(int keepFreeMb, int instanceMb, Ec2InstanceTypeCatalog types, LongSupplier availableMb,
                  Supplier<Instant> now) {
        this.keepFreeMb = keepFreeMb;
        this.instanceMb = instanceMb;
        this.types = types;
        this.availableMb = availableMb;
        this.now = now;
    }

    boolean enforced() {
        return keepFreeMb > 0;
    }

    /** What an instance of this type is counted with: the configured amount, else its type's memory; 0 if unknown. */
    long instanceMb(String type) {
        return instanceMb > 0 ? instanceMb : types.find(type).map(known -> (long) known.memoryMib).orElse(0L);
    }

    /**
     * How many of {@code wanted} instances fit: those with a place among the {@code places} reserved for them, and as
     * many more as the memory beside all reservations allows. Never fewer than {@code least}: those {@link #require}
     * refuses.
     */
    synchronized int fitting(String type, int least, int wanted, long reservedMb, int places) {
        long each = instanceMb(type);
        return !enforced() || each == 0 || wanted <= least ? wanted : Math.clamp(places
                + Math.max(0, availableMb.getAsLong() - keepFreeMb - reservedMb - growingMb()) / each, least, wanted);
    }

    /** Refuses more instances, each given by its type, when they do not fit beside {@code reservedMb}. */
    synchronized void require(Collection<String> instances, String zone, long reservedMb) {
        if (!enforced() || instances.isEmpty()) {
            return;
        }
        long available = availableMb.getAsLong();
        long promised = reservedMb + growingMb();
        if (available - promised - instances.stream().mapToLong(this::instanceMb).sum() < keepFreeMb) {
            String type = instances.iterator().next();
            LOG.warnv("Refused {0} instance(s) of {1}: {2} MiB of memory available, {3} MiB of it promised, {4} MiB kept"
                    + " free", instances.size(), type, available, promised, keepFreeMb);
            // The same words each time: an Auto Scaling group that tries again records a failure once for each message.
            throw new AwsException("InsufficientInstanceCapacity", "We currently do not have sufficient " + type
                    + " capacity in the Availability Zone you requested (" + zone + "). The machine that Floci runs on would"
                    + " have less than the " + keepFreeMb + " MiB of memory available that"
                    + " floci.services.ec2.host-memory-reserve-mb keeps free.", 500);
        }
    }

    /** Counts these instances, by their ID with their type, until the free memory shows what they take. */
    synchronized void launched(Map<String, String> instances) {
        if (enforced()) {
            instances.forEach((id, type) -> growing.put(id, new Growing(instanceMb(type), now.get())));
        }
    }

    private long growingMb() {
        Instant at = now.get();
        growing.values().removeIf(one -> !at.isBefore(one.since().plus(GROWS_FOR)));
        return growing.values().stream().mapToLong(one -> one.mb()
                * (GROWS_FOR.toMillis() - Duration.between(one.since(), at).toMillis()) / GROWS_FOR.toMillis()).sum();
    }

    /** The memory that this machine can still give, in MiB. Without {@code /proc/meminfo} nothing is refused. */
    static long availableOnThisMachine() {
        try {
            return available(Files.readAllLines(MEMINFO));
        } catch (IOException | IllegalArgumentException e) {
            LOG.warnv("The free memory of this machine is unknown, so no instance is refused for it: {0}", e.getMessage());
            return Long.MAX_VALUE / 2;
        }
    }

    static long available(List<String> meminfo) {
        return meminfo.stream().filter(line -> line.startsWith("MemAvailable:")).findFirst()
                .map(line -> Long.parseLong(line.replaceAll("\\D", "")) / 1024)
                .orElseThrow(() -> new IllegalArgumentException("no MemAvailable in /proc/meminfo"));
    }
}
