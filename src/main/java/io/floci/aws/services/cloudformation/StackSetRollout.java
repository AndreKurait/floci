package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackSetOperationPreferences;
import io.floci.aws.services.cloudformation.model.StackSetOperationResult;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Takes a stack set operation through its accounts and Regions, one Region after the other, and ends it where more
 * accounts of a Region failed than its {@code OperationPreferences} tolerate, none by default: "If the operation is
 * stopped in a Region, CloudFormation doesn't attempt the operation in any subsequent Regions." Regions deployed to in
 * {@code PARALLEL} do not end each other. A stop ends it in every Region: "StackSets will cancel all the unstarted
 * stack instance deployments and wait for those are in-progress to complete."
 *
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_StackSetOperationPreferences.html">StackSetOperationPreferences</a>
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_StopStackSetOperation.html">StopStackSetOperation</a>
 */
final class StackSetRollout {

    static final String TOLERANCE_EXCEEDED = "Cancelled since failure tolerance has exceeded";

    /**
     * What an operation does in one account and Region.
     *
     * @param mayFail whether its failure ends nothing, as the operation knows before that it can't be done there
     * @param deploy  does it, and answers with the instance and the {@code DetailedStatus} it has then
     * @param cancel  leaves it undone for the reason it is given, or null, and answers with the instance
     */
    record Task(String account, String region, String organizationalUnitId, boolean mayFail,
                Supplier<StackInstance> deploy, Function<String, StackInstance> cancel) {
    }

    private final StackSetOperationPreferences preferences;
    private final boolean ends;

    private StackSetRollout(StackSetOperationPreferences preferences, boolean ends) {
        this.preferences = preferences == null ? new StackSetOperationPreferences() : preferences;
        this.ends = ends;
    }

    /** One with the preferences of a request, or null for the defaults. */
    static StackSetRollout as(StackSetOperationPreferences preferences) {
        return new StackSetRollout(preferences, true);
    }

    /** One that no request asked for: it goes everywhere, whatever fails, and is FAILED where anything did. */
    static StackSetRollout everywhere() {
        return new StackSetRollout(null, false);
    }

    /**
     * Does the {@code tasks}, telling {@code progress} their results whenever one has changed. Those that aren't begun
     * with when {@code stopped} first says so are cancelled, without a reason, as AWS documents none.
     *
     * @return STOPPED where a stop left anything undone, FAILED where more failed in a Region than is tolerated, or
     *         SUCCEEDED
     */
    String run(List<Task> tasks, BooleanSupplier stopped, Consumer<List<StackSetOperationResult>> progress) {
        List<List<Task>> regions = inOrder(tasks);
        List<StackSetOperationResult> results = new ArrayList<>();
        regions.forEach(region -> region.forEach(task -> results.add(new StackSetOperationResult(task.account(),
                task.region(), task.organizationalUnitId(), "PENDING", null))));
        progress.accept(List.copyOf(results));
        boolean ended = false;
        boolean failed = false;
        boolean stopping = false;
        int next = 0;
        for (List<Task> region : regions) {
            boolean cancelled = ends && ended && !"PARALLEL".equals(preferences.getRegionConcurrencyType());
            int tolerated = tolerated(region.size());
            int atOnce = atOnce(region.size());
            int failures = 0;
            int ending = 0;
            for (int i = 0; i < region.size(); i++, next++) {
                Task task = region.get(i);
                if (i % atOnce == 0) {
                    cancelled |= ends && ending > tolerated;
                }
                stopping |= !cancelled && stopped.getAsBoolean();
                String reason = cancelled ? TOLERANCE_EXCEEDED : null;
                results.set(next, results.get(next).with(cancelled || stopping ? "CANCELLED" : "RUNNING", reason));
                progress.accept(List.copyOf(results));
                StackInstance instance;
                try {
                    instance = cancelled || stopping ? task.cancel().apply(reason) : task.deploy().get();
                } catch (RuntimeException e) {
                    results.set(next, results.get(next).with("FAILED", e.getMessage()));
                    results.replaceAll(result -> "PENDING".equals(result.status())
                            ? result.with("CANCELLED", null) : result);
                    progress.accept(List.copyOf(results));
                    throw e;
                }
                results.set(next, results.get(next).with(instance.getDetailedStatus(), instance.getStatusReason()));
                if ("FAILED".equals(instance.getDetailedStatus())) {
                    failures++;
                    ending += task.mayFail() ? 0 : 1;
                }
            }
            ended |= ending > tolerated;
            failed |= failures > tolerated;
        }
        progress.accept(List.copyOf(results));
        return stopping ? "STOPPED" : failed ? "FAILED" : "SUCCEEDED";
    }

    /** The tasks of each Region: those of the {@code RegionOrder} first, then the others as they are given. */
    private List<List<Task>> inOrder(List<Task> tasks) {
        Map<String, List<Task>> regions = new LinkedHashMap<>();
        preferences.getRegionOrder().forEach(region -> regions.put(region, new ArrayList<>()));
        tasks.forEach(task -> regions.computeIfAbsent(task.region(), ignored -> new ArrayList<>()).add(task));
        return List.copyOf(regions.values());
    }

    /** "When calculating the number of accounts based on the specified percentage, CloudFormation rounds down". */
    private int tolerated(int accounts) {
        if (preferences.getFailureToleranceCount() != null) {
            return preferences.getFailureToleranceCount();
        }
        return shareOf(accounts, preferences.getFailureTolerancePercentage());
    }

    /**
     * How many accounts of a Region are begun with before the failures among them count. By default it is one, as
     * {@code STRICT_FAILURE_TOLERANCE} begins with no more than could all fail; {@code SOFT_FAILURE_TOLERANCE} keeps to
     * the {@code MaxConcurrentCount} or percentage.
     */
    private int atOnce(int accounts) {
        if (!"SOFT_FAILURE_TOLERANCE".equals(preferences.getConcurrencyMode())) {
            return 1;
        }
        return Math.max(1, preferences.getMaxConcurrentCount() != null ? preferences.getMaxConcurrentCount()
                : shareOf(accounts, preferences.getMaxConcurrentPercentage()));
    }

    private static int shareOf(int accounts, Integer percentage) {
        return percentage == null ? 0 : (int) ((long) accounts * percentage / 100);
    }
}
