package io.floci.aws.services.ec2;

import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The instances whose last instance status check failed. An instance that is not among them passes, which is also what
 * one that has not been checked yet counts as. {@link Ec2StatusCheckPublisher} makes the checks.
 */
@ApplicationScoped
public class Ec2InstanceStatusChecks {

    /**
     * @param since when the first of the failed checks was made
     * @param inARow the failed checks since the last one that passed, without those that every instance failed
     */
    public record Failure(Instant since, int inARow) {
    }

    private volatile Map<String, Failure> failures = Map.of();

    /** Empty for an instance that passes. */
    public Optional<Failure> failure(String instanceId) {
        return Optional.ofNullable(failures.get(instanceId));
    }

    /**
     * Takes the result of one check of all running instances. With {@code ofTheHost} the failure says nothing about the
     * instances themselves, so nothing that counts failed checks may act on it.
     */
    public void checked(Set<String> failed, boolean ofTheHost, Instant now) {
        Map<String, Failure> latest = new HashMap<>();
        for (String instanceId : failed) {
            Failure before = failures.getOrDefault(instanceId, new Failure(now, 0));
            latest.put(instanceId, new Failure(before.since(), ofTheHost ? 0 : before.inARow() + 1));
        }
        failures = Map.copyOf(latest);
    }
}
