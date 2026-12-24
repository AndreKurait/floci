package io.floci.aws.services.ec2.net;

import io.floci.aws.core.common.RequestScopes;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

/** Starts and stops the network interfaces of one load balancer or endpoint side by side. */
public final class InterfaceLaunches {
    /** As many zones as a Region offers at most, so a load balancer's or an endpoint's zones all start at once. */
    public static final int CONCURRENCY = 8;

    private InterfaceLaunches() {
    }

    /**
     * Runs {@code launches}, one for each interface of a load balancer or an endpoint, at once, though no more than
     * {@link #CONCURRENCY}, and returns their results in order. All end before a failure is thrown, so the
     * caller's cleanup races none of them.
     */
    public static <T> List<T> together(String account, String region, List<Supplier<T>> launches) {
        if (launches.isEmpty()) {
            return List.of();
        }
        if (launches.size() == 1) {
            return List.of(launches.getFirst().get());
        }
        List<Future<T>> started = new ArrayList<>();
        List<StartTimes> times = new ArrayList<>();
        try (ExecutorService workers = Executors.newFixedThreadPool(Math.min(CONCURRENCY, launches.size()),
                Thread.ofVirtual().factory())) {
            for (Supplier<T> launch : launches) {
                Supplier<T> timed = StartTimes.beside(times, launch);
                started.add(workers.submit(() -> RequestScopes.callAs(account, region, timed)));
            }
        }
        StartTimes.longest(times);
        List<T> results = new ArrayList<>();
        RuntimeException failure = null;
        for (Future<T> launch : started) {
            try {
                results.add(launch.get());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while connecting network interfaces", interrupted);
            } catch (ExecutionException failed) {
                RuntimeException cause = failed.getCause() instanceof RuntimeException runtime ? runtime
                        : new IllegalStateException("Could not connect a network interface", failed.getCause());
                if (failure == null) {
                    failure = cause;
                } else if (failure != cause) {
                    failure.addSuppressed(cause);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        return List.copyOf(results);
    }
}
