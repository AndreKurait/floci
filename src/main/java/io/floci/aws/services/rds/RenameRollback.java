package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import org.jboss.logging.Logger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * What puts the old name of a renamed cluster or instance back, collected as the rename goes: one that fails part way
 * leaves the resource, and all that names it, under the name it had.
 */
public final class RenameRollback {

    private static final Logger LOG = Logger.getLogger(RenameRollback.class);

    private final Deque<Runnable> undo = new ArrayDeque<>();

    private RenameRollback() {
    }

    /** Runs {@code rename}; if it fails, what it handed to {@link #onFailure} runs, the last first. */
    public static void run(Consumer<RenameRollback> rename) {
        RenameRollback rollback = new RenameRollback();
        try {
            rename.accept(rollback);
        } catch (RuntimeException | Error failure) {
            rollback.undoAfter(failure);
            throw failure;
        }
    }

    /**
     * Runs {@code rest}, the steps after a record has its new name, for a rename that a stop of Floci cut short. If one
     * fails, those before it stay done, and {@code rest} can run again.
     */
    public static void finish(Consumer<RenameRollback> rest) {
        rest.accept(new RenameRollback());
    }

    /** Runs {@code finish} at a start, in the account and Region of {@code arn}, whose rename was cut short. */
    public static void finishAtStart(String arn, Runnable finish) {
        try {
            AwsArnUtils.Arn renamed = AwsArnUtils.parse(arn);
            RequestScopes.runAs(renamed.accountId(), renamed.region(), finish);
        } catch (RuntimeException e) {
            LOG.warnv(e, "The rename of {0} is still unfinished; the next start tries again", arn);
        }
    }

    /** Runs {@code back} when a later step of the rename fails. */
    public void onFailure(Runnable back) {
        undo.push(back);
    }

    /**
     * Sets a field of a stored record to {@code now} and stores the record; when this or a later step fails, sets it to
     * {@code was} and stores that.
     */
    public <T> void change(Consumer<T> field, T was, T now, Runnable store) {
        onFailure(() -> {
            field.accept(was);
            store.run();
        });
        field.accept(now);
        store.run();
    }

    private void undoAfter(Throwable failure) {
        while (!undo.isEmpty()) {
            try {
                undo.pop().run();
            } catch (RuntimeException | Error stuck) {
                if (stuck != failure) {
                    failure.addSuppressed(stuck);
                }
            }
        }
    }

    /** The {@code names} with {@code to} in the place of {@code from}. */
    public static List<String> replaced(List<String> names, String from, String to) {
        return names.stream().map(name -> name.equals(from) ? to : name)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /**
     * Runs {@code change} holding the monitor of every name in {@code monitors}, taken in the order of the names, so
     * that two renames never wait for each other.
     */
    public static <T> T holding(Map<String, Object> monitors, Supplier<T> change) {
        return holding(List.copyOf(new TreeMap<>(monitors).values()), 0, change);
    }

    private static <T> T holding(List<Object> monitors, int next, Supplier<T> change) {
        if (next == monitors.size()) {
            return change.get();
        }
        synchronized (monitors.get(next)) {
            return holding(monitors, next + 1, change);
        }
    }
}
