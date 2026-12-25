package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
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
 * <p>The free memory does not show yet what was granted a moment ago, so that is promised here. A place in a Capacity
 * Reservation counts in full until a launch has used it, for {@link #PLACES_COUNT_FOR} at most. An instance counts with a
 * share that falls to nothing within {@link #GROWS_FOR} of its launch.
 */
final class Ec2HostMemory {

    /** Measured with instances that run a JVM and some agents: two thirds after 30 seconds, nearly all after 60. */
    static final Duration GROWS_FOR = Duration.ofSeconds(45);

    /**
     * An application that reserves what it is about to launch does so at once: of 206 measured launches the median came
     * 25 seconds after its reservation and the last one after 92. For places that are still free later, nobody waits.
     */
    static final Duration PLACES_COUNT_FOR = Duration.ofMinutes(2);

    private static final Logger LOG = Logger.getLogger(Ec2HostMemory.class);
    private static final Path MEMINFO = Path.of("/proc/meminfo");

    private final int keepFreeMb;
    private final int instanceMb;
    private final Ec2InstanceTypeCatalog types;
    private final LongSupplier availableMb;
    private final Supplier<Instant> now;
    /** By the ID of the instance. */
    private final Map<String, Growing> growing = new HashMap<>();
    /** By the ID of the Capacity Reservation. */
    private final Map<String, Reserved> reserved = new HashMap<>();

    private record Growing(long mb, Instant since) {
    }

    private record Reserved(long mb, int places, Instant since) {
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
     * How many of {@code wanted} instances fit: those with one of {@code places} reserved for them, and as many more as the
     * memory beside all promises allows. Never fewer than {@code least}: those {@link #require} refuses.
     */
    synchronized int fitting(String type, int least, int wanted, int places) {
        long each = instanceMb(type);
        return !enforced() || each == 0 || wanted <= least ? wanted : Math.clamp(places
                + Math.max(0, availableMb.getAsLong() - keepFreeMb - promisedMb(List.of())) / each, least, wanted);
    }

    /**
     * Refuses more instances, each given by its type, when they do not fit. The {@code placed} ones start beside them in
     * places of Capacity Reservations and are not refused; {@code used} names the reservation of each such place.
     */
    synchronized void require(Collection<String> instances, String zone, Collection<String> placed, List<String> used) {
        if (!enforced() || instances.isEmpty()) {
            return;
        }
        long available = availableMb.getAsLong();
        long promised = promisedMb(used) + placed.stream().mapToLong(this::instanceMb).sum();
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

    /** Counts these instances, by their ID with their type, and no longer the places that they used. */
    synchronized void launched(Map<String, String> instances, List<String> used) {
        if (enforced()) {
            instances.forEach((id, type) -> growing.put(id, new Growing(instanceMb(type), now.get())));
            used.forEach(id -> reserved.computeIfPresent(id, (same, one) ->
                    new Reserved(one.mb(), Math.max(0, one.places() - 1), one.since())));
        }
    }

    /** Counts so many more places of this Capacity Reservation, or fewer. */
    synchronized void reserved(String reservation, String type, int places) {
        if (enforced() && places != 0) {
            int before = places(reservation);
            reserved.put(reservation, new Reserved(instanceMb(type), Math.max(0, before + places), now.get()));
        }
    }

    synchronized void cancelled(String reservation) {
        reserved.remove(reservation);
    }

    synchronized void clear() {
        reserved.clear();
        growing.clear();
    }

    /** How many places of this Capacity Reservation still count. */
    synchronized int places(String reservation) {
        Reserved one = reserved.get(reservation);
        return one == null || !now.get().isBefore(one.since().plus(PLACES_COUNT_FOR)) ? 0 : one.places();
    }

    /** What the places that are not {@code used} now, and the instances that still grow, will take. */
    private long promisedMb(List<String> used) {
        Instant at = now.get();
        reserved.values().removeIf(one -> !at.isBefore(one.since().plus(PLACES_COUNT_FOR)));
        growing.values().removeIf(one -> !at.isBefore(one.since().plus(GROWS_FOR)));
        return reserved.entrySet().stream().mapToLong(one -> one.getValue().mb()
                        * Math.max(0, one.getValue().places() - Collections.frequency(used, one.getKey()))).sum()
                + growing.values().stream().mapToLong(one -> one.mb()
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
