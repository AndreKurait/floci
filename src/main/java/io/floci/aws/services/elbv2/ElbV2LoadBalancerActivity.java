package io.floci.aws.services.elbv2;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What each load balancer's data plane did since the last drain: the raw counts behind the load balancer capacity
 * units CloudWatch reports. A drain hands the counts over and starts the next window, so each count lands in the
 * minute it was made in. Connections are told apart by identity and held weakly, so a closed connection leaves no
 * entry behind.
 *
 * <p>shortcut: every processed byte is priced as an EC2 target's, though AWS prices a Lambda target's at 0.4 of that,
 * and a WebSocket's bytes are counted only once the response body ends; upgrade when a test needs either.
 */
final class ElbV2LoadBalancerActivity {

    /** The counts of one window. */
    record Snapshot(long requests, long newConnections, long activeConnections, long processedBytes,
                    long ruleEvaluations) {}

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    // Connections already seen by any window; weak so a closed connection is forgotten.
    private final Set<Object> knownConnections = Collections.newSetFromMap(new WeakHashMap<>());

    /**
     * A request reached the load balancer's rules.
     *
     * @param connection      the client connection it arrived on, or null when unknown
     * @param ruleEvaluations how many rules were tried before one matched
     */
    void request(String loadBalancerArn, Object connection, int ruleEvaluations) {
        boolean first = connection != null && firstSight(connection);
        // Counted inside compute, so a drain cannot detach the window between finding it and counting in it.
        windows.compute(loadBalancerArn, (arn, window) -> {
            Window current = window == null ? new Window() : window;
            current.request(connection, first, ruleEvaluations);
            return current;
        });
    }

    private boolean firstSight(Object connection) {
        synchronized (knownConnections) {
            return knownConnections.add(connection);
        }
    }

    /** {@code bytes} crossed the load balancer for one finished request, in either direction. */
    void bytes(String loadBalancerArn, long bytes) {
        windows.compute(loadBalancerArn, (arn, window) -> {
            Window current = window == null ? new Window() : window;
            current.bytes(bytes);
            return current;
        });
    }

    /** Takes every load balancer's counts and starts a new window; one that did nothing is absent. */
    Map<String, Snapshot> drain() {
        Map<String, Snapshot> drained = new HashMap<>();
        for (String arn : windows.keySet()) {
            Window window = windows.remove(arn);
            if (window != null) {
                drained.put(arn, window.snapshot());
            }
        }
        return drained;
    }

    private static final class Window {
        private final Set<Object> connections = Collections.newSetFromMap(new IdentityHashMap<>());
        private long requests;
        private long newConnections;
        private long processedBytes;
        private long ruleEvaluations;

        synchronized void request(Object connection, boolean first, int evaluations) {
            requests++;
            ruleEvaluations += evaluations;
            if (first) {
                newConnections++;
            }
            if (connection != null) {
                connections.add(connection);
            }
        }

        synchronized void bytes(long bytes) {
            processedBytes += bytes;
        }

        synchronized Snapshot snapshot() {
            return new Snapshot(requests, newConnections, connections.size(), processedBytes, ruleEvaluations);
        }
    }
}
