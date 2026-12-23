package io.floci.aws.services.lambda;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * What the pollers of the event source mappings did since the last AWS/Lambda event source mapping metrics tick, as
 * the events they polled, filtered out, invoked the function with, failed to invoke it with, deleted from an SQS
 * queue, dropped from a stream, and delivered to an OnFailure destination.
 */
@ApplicationScoped
public class EventSourceMappingActivity {

    /** The events of one mapping within one tick. */
    record Snapshot(long polled, long filteredOut, long invoked, long failedInvoke, long deleted, long dropped,
                    long onFailureDestinationDelivered) {
    }

    private static final class Counters {
        final LongAdder polled = new LongAdder();
        final LongAdder filteredOut = new LongAdder();
        final LongAdder invoked = new LongAdder();
        final LongAdder failedInvoke = new LongAdder();
        final LongAdder deleted = new LongAdder();
        final LongAdder dropped = new LongAdder();
        final LongAdder onFailureDestinationDelivered = new LongAdder();
    }

    private final Map<String, Counters> mappings = new ConcurrentHashMap<>();

    void polled(String uuid, long events) {
        counters(uuid).polled.add(events);
    }

    void filteredOut(String uuid, long events) {
        counters(uuid).filteredOut.add(events);
    }

    void invoked(String uuid, long events) {
        counters(uuid).invoked.add(events);
    }

    void failedInvoke(String uuid, long events) {
        counters(uuid).failedInvoke.add(events);
    }

    void deleted(String uuid, long events) {
        counters(uuid).deleted.add(events);
    }

    void dropped(String uuid, long events) {
        counters(uuid).dropped.add(events);
    }

    void onFailureDestinationDelivered(String uuid, long events) {
        counters(uuid).onFailureDestinationDelivered.add(events);
    }

    /** Hands over what a mapping did since the previous call and starts its next tick empty. */
    Snapshot drain(String uuid) {
        Counters counters = mappings.get(uuid);
        if (counters == null) {
            return new Snapshot(0, 0, 0, 0, 0, 0, 0);
        }
        return new Snapshot(counters.polled.sumThenReset(), counters.filteredOut.sumThenReset(),
                counters.invoked.sumThenReset(), counters.failedInvoke.sumThenReset(),
                counters.deleted.sumThenReset(), counters.dropped.sumThenReset(),
                counters.onFailureDestinationDelivered.sumThenReset());
    }

    /** Forgets the mappings that are gone, so the counters of a deleted mapping do not outlive it. */
    void retainOnly(Set<String> uuids) {
        mappings.keySet().retainAll(uuids);
    }

    private Counters counters(String uuid) {
        return mappings.computeIfAbsent(uuid, ignored -> new Counters());
    }
}
