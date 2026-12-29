package io.floci.aws.services.ec2;

import jakarta.enterprise.context.ApplicationScoped;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The instances whose last instance status check failed. An instance that is not among them passes, which is also what
 * one that has not been checked yet counts as. {@link Ec2StatusCheckPublisher} makes the checks.
 */
@ApplicationScoped
public class Ec2InstanceStatusChecks {

    /**
     * @param since when the first of the failed checks was made
     * @param inARow the failed checks since the last one that passed, that every instance failed or that was not made
     */
    public record Failure(Instant since, int inARow) {
    }

    /** Checks are a minute apart. After a longer time nobody knows what the instance did in between. */
    private static final Duration LONGEST_GAP = Duration.ofSeconds(90);

    private volatile Map<String, Failure> failures = Map.of();
    private Instant lastCheck = Instant.MIN;
    /** The containers being captured, and how many captures of each are under way; 0 until the next check begins. */
    private final Map<String, Integer> captures = new ConcurrentHashMap<>();
    /** The containers whose capture failed, perhaps only for this process: Docker may still be at work on them. */
    private final Set<String> failedCaptures = ConcurrentHashMap.newKeySet();
    /** The containers that a check of this Floci saw running, and that did not end since. */
    private volatile Set<String> seenRunning = Set.of();

    /** Empty for an instance that passes. */
    public Optional<Failure> failure(String instanceId) {
        return Optional.ofNullable(failures.get(instanceId));
    }

    /** The failed checks in a row of an instance; 0 where the last check is so old that it says nothing of now. */
    synchronized int failedInARow(String instanceId, Instant now) {
        return now.isAfter(lastCheck.plus(LONGEST_GAP)) ? 0 : failure(instanceId).map(Failure::inARow).orElse(0);
    }

    /**
     * Takes the result of one check of all running instances. With {@code ofTheHost} the failure says nothing about the
     * instances themselves, so nothing that counts failed checks may act on it.
     */
    public synchronized void checked(Set<String> failed, boolean ofTheHost, Instant now) {
        boolean goesOn = !ofTheHost && !now.isAfter(lastCheck.plus(LONGEST_GAP));
        lastCheck = now;
        Map<String, Failure> latest = new HashMap<>();
        for (String instanceId : failed) {
            Failure before = failures.getOrDefault(instanceId, new Failure(now, 0));
            latest.put(instanceId, new Failure(before.since(),
                    ofTheHost ? 0 : goesOn ? before.inARow() + 1 : 1));
        }
        failures = Map.copyOf(latest);
    }

    /** Runs {@code capture}, a commit of the container, for which Docker pauses it: that is no failure of the instance. */
    <T> T capturing(String containerId, Supplier<T> capture) {
        captures.merge(containerId, 1, Integer::sum);
        try {
            return capture.get();
        } catch (RuntimeException e) {
            failedCaptures.add(containerId);
            throw e;
        } finally {
            captures.computeIfPresent(containerId, (id, underWay) -> underWay - 1);
        }
    }

    /** To be called before Docker is asked, so that {@link #captured} has the captures that end while it answers. */
    void checkBegins() {
        captures.values().removeIf(underWay -> underWay == 0);
    }

    /**
     * Whether a capture may be why the container is, or was a moment ago, paused. One that this Floci never saw running
     * may be captured for the Floci before it: Docker may go on with a commit when the one who asked for it is gone.
     */
    boolean isCaptured(String containerId) {
        return captures.containsKey(containerId) || failedCaptures.contains(containerId)
                || !seenRunning.contains(containerId);
    }

    /** Takes what Docker says of all containers, and returns those of {@code paused} that a capture may have paused. */
    Set<String> captured(Set<String> paused, Set<String> running) {
        failedCaptures.retainAll(paused);
        Set<String> seen = new HashSet<>(seenRunning);
        seen.retainAll(paused);
        seen.addAll(running);
        seenRunning = Set.copyOf(seen);
        return paused.stream().filter(this::isCaptured).collect(Collectors.toSet());
    }
}
