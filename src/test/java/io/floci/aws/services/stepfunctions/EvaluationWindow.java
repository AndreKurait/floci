package io.floci.aws.services.stepfunctions;

import java.io.PrintStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.List;

/** Private diagnostic; initialize before the measured evaluation. */
public final class EvaluationWindow {
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final List<GarbageCollectorMXBean> COLLECTORS =
            ManagementFactory.getGarbageCollectorMXBeans();

    @FunctionalInterface
    public interface Operation<T> {
        T run() throws Exception;
    }

    private record Sample(long wallMillis, long monotonicNanos, long cpuNanos,
                          long gcCount, long gcMillis) {}

    public static <T> T measure(Operation<T> operation, PrintStream output) throws Exception {
        Sample before = sample();
        boolean returned = false;
        try {
            T result = operation.run();
            returned = true;
            return result;
        } finally {
            Sample after = sample();
            if (before != null && after != null) {
                output.printf("{\"kind\":\"evaluation-window\",\"threadId\":%d,"
                        + "\"returned\":%s,\"startWallMillis\":%d,\"endWallMillis\":%d,"
                        + "\"wallElapsedMillis\":%d,\"monotonicElapsedNanos\":%d,"
                        + "\"threadCpuNanos\":%d,\"processGcCount\":%d,\"processGcMillis\":%d}%n",
                        Thread.currentThread().threadId(), returned, before.wallMillis(), after.wallMillis(),
                        after.wallMillis() - before.wallMillis(), after.monotonicNanos() - before.monotonicNanos(),
                        difference(before.cpuNanos(), after.cpuNanos()),
                        difference(before.gcCount(), after.gcCount()), difference(before.gcMillis(), after.gcMillis()));
            } else {
                output.println("{\"kind\":\"evaluation-window\",\"metricsUnavailable\":true}");
            }
        }
    }

    private static long difference(long before, long after) {
        return before < 0 || after < before ? -1 : after - before;
    }

    private static Sample sample() {
        try {
            long count = 0;
            long millis = 0;
            for (GarbageCollectorMXBean collector : COLLECTORS) {
                long currentCount = collector.getCollectionCount();
                long currentMillis = collector.getCollectionTime();
                count = count < 0 || currentCount < 0 ? -1 : count + currentCount;
                millis = millis < 0 || currentMillis < 0 ? -1 : millis + currentMillis;
            }
            long cpu = THREADS.isCurrentThreadCpuTimeSupported() && THREADS.isThreadCpuTimeEnabled()
                    ? THREADS.getCurrentThreadCpuTime() : -1;
            return new Sample(System.currentTimeMillis(), System.nanoTime(), cpu, count, millis);
        } catch (RuntimeException unavailable) {
            // Optional telemetry must not prevent the original evaluation from running.
            return null;
        }
    }
}
