package io.floci.aws.services.ec2.net;

import org.jboss.logging.Logger;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Where the start of a load balancer's or an endpoint's network interfaces spends its time, for one log line. The code
 * that does a step adds to the start it runs for; outside a start it counts nothing.
 */
public final class StartTimes {
    /** What is told apart from Docker, which is the rest. */
    public enum Step { WAITING, POLICIES, ROUTES }

    private static final Logger LOG = Logger.getLogger(StartTimes.class);
    private static final ScopedValue<StartTimes> CURRENT = ScopedValue.newInstance();

    private final Map<Step, Long> spent = new EnumMap<>(Step.class);

    /** Runs {@code start}, which waited {@code waited} nanoseconds for its turn, and logs its times if it succeeds. */
    public static <T> T logged(String owner, int interfaces, long waited, Supplier<T> start) {
        StartTimes times = new StartTimes();
        times.add(Step.WAITING, waited);
        long started = System.nanoTime();
        T result = times.during(start);
        LOG.infov("Started {0} network interfaces of {1} in {2}", interfaces, owner,
                times.summary(waited + System.nanoTime() - started));
        return result;
    }

    /** Counts the time since {@code started}, a {@link System#nanoTime()}. */
    public static void since(Step step, long started) {
        spent(step, System.nanoTime() - started);
    }

    public static void spent(Step step, long nanos) {
        if (CURRENT.isBound()) {
            CURRENT.get().add(step, nanos);
        }
    }

    /** {@code work} for a thread of its own beside others, counting for itself until {@link #longest} joins them. */
    public static <T> Supplier<T> beside(List<StartTimes> members, Supplier<T> work) {
        StartTimes own = new StartTimes();
        members.add(own);
        return () -> own.during(work);
    }

    /** Counts work that ran side by side and has ended: a step took as long as it took the slowest of them. */
    public static void longest(List<StartTimes> members) {
        for (Step step : Step.values()) {
            spent(step, members.stream().mapToLong(member -> member.spent(step)).max().orElse(0));
        }
    }

    <T> T during(Supplier<T> work) {
        return ScopedValue.where(CURRENT, this).call(work::get);
    }

    private void add(Step step, long nanos) {
        spent.merge(step, nanos, Long::sum);
    }

    private long spent(Step step) {
        return spent.getOrDefault(step, 0L);
    }

    String summary(long total) {
        long docker = total - spent.values().stream().mapToLong(Long::longValue).sum();
        return seconds(total) + " s: Docker " + seconds(docker) + " s, waiting " + seconds(spent(Step.WAITING))
                + " s, policies " + seconds(spent(Step.POLICIES)) + " s, routes " + seconds(spent(Step.ROUTES)) + " s";
    }

    private static String seconds(long nanos) {
        return String.format(Locale.ROOT, "%.1f", nanos / (double) TimeUnit.SECONDS.toNanos(1));
    }
}
