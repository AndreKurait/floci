package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackSetOperationPreferences;
import io.floci.aws.services.cloudformation.model.StackSetOperationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Where a stack set operation ends, by the failures its {@code OperationPreferences} tolerate. */
class StackSetRolloutTest {

    private final StackSetOperationPreferences preferences = new StackSetOperationPreferences();
    private final List<List<StackSetOperationResult>> told = new ArrayList<>();
    /** How the results begin that were told when the stop comes. */
    private String stopsAt = "never";

    /**
     * @param failing  the accounts that fail, each with its Region's letter
     * @param expected the results in the order they are worked on: S(ucceeded), F(ailed) or C(ancelled)
     */
    @ParameterizedTest
    @CsvSource({
            "'',        ,      , '',         SUCCEEDED, a1:S a2:S a3:S b1:S b2:S b3:S",
            "'',        ,      , a1,         FAILED,    a1:F a2:C a3:C b1:C b2:C b3:C",
            "'',        ,      , b2,         FAILED,    a1:S a2:S a3:S b1:S b2:F b3:C",
            "'',       1,      , a1,         SUCCEEDED, a1:F a2:S a3:S b1:S b2:S b3:S",
            "'',       1,      , a1 b1,      SUCCEEDED, a1:F a2:S a3:S b1:F b2:S b3:S",
            "'',       1,      , a1 a2,      FAILED,    a1:F a2:F a3:C b1:C b2:C b3:C",
            "'',       1,      , a2 a3,      FAILED,    a1:S a2:F a3:F b1:C b2:C b3:C",
            "'',        ,    33, a1,         FAILED,    a1:F a2:C a3:C b1:C b2:C b3:C",
            "'',        ,    34, a1,         SUCCEEDED, a1:F a2:S a3:S b1:S b2:S b3:S",
            "'',        ,   100, a1 a2 a3,   SUCCEEDED, a1:F a2:F a3:F b1:S b2:S b3:S",
            "PARALLEL,  ,      , a1,         FAILED,    a1:F a2:C a3:C b1:S b2:S b3:S",
            "SEQUENTIAL,,      , a1,         FAILED,    a1:F a2:C a3:C b1:C b2:C b3:C"})
    void anOperationEndsWhereMoreAccountsOfARegionFailThanItTolerates(
            String concurrency, Integer count, Integer percentage, String failing, String status, String expected) {
        preferences.setRegionConcurrencyType(concurrency.isEmpty() ? null : concurrency);
        preferences.setFailureToleranceCount(count);
        preferences.setFailureTolerancePercentage(percentage);

        assertEquals(status + " " + expected, run(StackSetRollout.as(preferences), Set.of(failing.split(" "))));
    }

    @Test
    void withoutPreferencesNoFailureIsTolerated() {
        assertEquals("FAILED a1:F a2:C a3:C b1:C b2:C b3:C", run(StackSetRollout.as(null), Set.of("a1")));
    }

    @Test
    void theRegionsOfTheOrderComeFirst() {
        preferences.setRegionOrder(List.of("c", "b"));

        assertEquals("FAILED b1:F b2:C b3:C a1:C a2:C a3:C", run(StackSetRollout.as(preferences), Set.of("b1")));
    }

    /** Accounts begun with together are all done, whichever of them fails. */
    @ParameterizedTest
    @CsvSource({
            "STRICT_FAILURE_TOLERANCE, 2,    , a1:F a2:C a3:C",
            "SOFT_FAILURE_TOLERANCE,   2,    , a1:F a2:S a3:C",
            "SOFT_FAILURE_TOLERANCE,   3,    , a1:F a2:S a3:S",
            "SOFT_FAILURE_TOLERANCE,    ,  67, a1:F a2:S a3:C",
            "SOFT_FAILURE_TOLERANCE,    ,  10, a1:F a2:C a3:C",
            "SOFT_FAILURE_TOLERANCE,    ,    , a1:F a2:C a3:C"})
    void softFailureToleranceKeepsToTheConcurrencyAskedFor(String mode, Integer count, Integer percentage,
                                                           String expected) {
        preferences.setConcurrencyMode(mode);
        preferences.setMaxConcurrentCount(count);
        preferences.setMaxConcurrentPercentage(percentage);

        assertEquals("FAILED " + expected + " b1:C b2:C b3:C", run(StackSetRollout.as(preferences), Set.of("a1")));
    }

    @Test
    void anOperationNobodyAskedForGoesEverywhere() {
        assertEquals("FAILED a1:F a2:S a3:S b1:S b2:S b3:S", run(StackSetRollout.everywhere(), Set.of("a1")));
    }

    @Test
    void anInstanceKnownToBeInoperableFailsWithoutEndingTheOthers() {
        String status = StackSetRollout.as(preferences).run(List.of(task("a1", true, () -> instance("FAILED")),
                task("a2", false, () -> instance("SUCCEEDED")), task("b1", false, () -> instance("SUCCEEDED"))),
                () -> false, told::add);

        assertEquals("FAILED a1:F a2:S b1:S", status + " " + letters(told.getLast()));
    }

    @Test
    void theResultsAreToldAsTheyChange() {
        run(StackSetRollout.as(preferences), Set.of("a2"));

        assertEquals("a1:P a2:P a3:P b1:P b2:P b3:P", letters(told.getFirst()));
        assertEquals("a1:R a2:P a3:P b1:P b2:P b3:P", letters(told.get(1)));
        assertEquals("a1:S a2:R a3:P b1:P b2:P b3:P", letters(told.get(2)));
        assertEquals("a1:S a2:F a3:C b1:C b2:C b3:C", letters(told.getLast()));
    }

    /** What is in progress as the stop comes is finished, and nothing after it is begun with, in no Region. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "SEQUENTIAL | a1:P       |    | STOPPED a1:C a2:C a3:C b1:C b2:C b3:C",
            "SEQUENTIAL | a1:S a2:R  |    | STOPPED a1:S a2:S a3:C b1:C b2:C b3:C",
            "PARALLEL   | a1:S a2:R  |    | STOPPED a1:S a2:S a3:C b1:C b2:C b3:C",
            "SEQUENTIAL | a1:S a2:R  | a2 | FAILED a1:S a2:F a3:C b1:C b2:C b3:C",
            "PARALLEL   | a1:S a2:F  | a2 | STOPPED a1:S a2:F a3:C b1:C b2:C b3:C"})
    void aStopCancelsWhatIsNotBegunWith(String regionConcurrency, String at, String failing, String expected) {
        preferences.setRegionConcurrencyType(regionConcurrency);
        stopsAt = at;

        assertEquals(expected, run(StackSetRollout.as(preferences), failing == null ? Set.of() : Set.of(failing)));
    }

    @Test
    void aStopEndsAnOperationNobodyAskedForAndGivesNoReason() {
        stopsAt = "a1:F";

        assertEquals("STOPPED a1:F a2:S a3:C b1:C b2:C b3:C", run(StackSetRollout.everywhere(), Set.of("a1")));
        assertNull(told.getLast().getLast().statusReason());
    }

    @Test
    void anErrorEndsTheOperationThereAndGoesOn() {
        IllegalStateException error = new IllegalStateException("no such parameter");
        List<StackSetRollout.Task> tasks = List.of(task("a1", false, () -> instance("SUCCEEDED")),
                task("a2", false, () -> { throw error; }), task("b1", false, () -> instance("SUCCEEDED")));

        assertEquals(error, assertThrows(IllegalStateException.class,
                () -> StackSetRollout.as(preferences).run(tasks, () -> false, told::add)));
        assertEquals("a1:S a2:F b1:C", letters(told.getLast()));
        assertEquals("no such parameter", told.getLast().get(1).statusReason());
    }

    private String run(StackSetRollout rollout, Set<String> failing) {
        List<StackSetRollout.Task> tasks = Arrays.stream("a1 a2 a3 b1 b2 b3".split(" "))
                .map(name -> task(name, false, () -> instance(failing.contains(name) ? "FAILED" : "SUCCEEDED")))
                .toList();
        return rollout.run(tasks, () -> !told.isEmpty() && letters(told.getLast()).startsWith(stopsAt),
                told::add) + " " + letters(told.getLast());
    }

    private static StackSetRollout.Task task(String name, boolean mayFail, Supplier<StackInstance> deploy) {
        return new StackSetRollout.Task(name.substring(1), name.substring(0, 1), null, mayFail, deploy,
                StackSetRolloutTest::cancelled);
    }

    private static StackInstance cancelled(String reason) {
        StackInstance instance = instance("CANCELLED");
        instance.setStatusReason(reason);
        return instance;
    }

    private static StackInstance instance(String detailedStatus) {
        StackInstance instance = new StackInstance();
        instance.setDetailedStatus(detailedStatus);
        return instance;
    }

    private static String letters(List<StackSetOperationResult> results) {
        return results.stream().map(result -> result.region() + result.account() + ":" + result.status().charAt(0))
                .collect(Collectors.joining(" "));
    }
}
