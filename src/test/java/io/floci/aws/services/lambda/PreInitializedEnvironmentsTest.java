package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.core.common.docker.LaunchActivity;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyCheckedLauncher;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyRefusedException;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiPortsExhaustedException;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The environments of functions that {@code pre-initialized-functions} names: a call finds one ready, or misses nothing. */
@Timeout(30)
class PreInitializedEnvironmentsTest {

    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(1);

    private final LambdaRuntimeLauncher launcher = mock(LambdaRuntimeLauncher.class);
    private final LambdaEnvironmentKeyAuthorizer keys = mock(LambdaEnvironmentKeyAuthorizer.class);
    private final MutableClock clock = new MutableClock();
    private WarmPool pool;

    @AfterEach
    void stop() {
        pool.shutdown();
    }

    private void start(String... functions) {
        start(0, functions);
    }

    private void start(int maxTotal, String... functions) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        when(lambda.containerIdleTimeoutSeconds()).thenReturn((int) IDLE_TIMEOUT.toSeconds());
        when(lambda.warmPoolMaxPerFunction()).thenReturn(Optional.empty());
        when(lambda.warmPoolMaxTotal()).thenReturn(maxTotal);
        when(lambda.containerDrainTimeoutSeconds()).thenReturn(15);
        when(lambda.preInitializedFunctions()).thenReturn(Optional.of(List.of(functions)));
        when(launcher.isAlive(any())).thenReturn(true);
        pool = new WarmPool(new EnvironmentKeyCheckedLauncher(launcher, keys), config, clock);
        pool.evictions = Runnable::run;
    }

    private static LambdaFunction function(String name) {
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName(name);
        function.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:" + name);
        return function;
    }

    private static ContainerHandle environment(String id) {
        return new ContainerHandle(id, "orders", mock(RuntimeApiServer.class), ContainerState.COLD);
    }

    private static ContainerHandle environmentThatFailsToInitialize(String id) throws Exception {
        ContainerHandle environment = environment(id);
        doThrow(new ExecutionException("init failed", null)).when(environment.getRuntimeApiServer())
                .awaitInitialization(anyLong());
        return environment;
    }

    /** Set under the locks a call needs to take the environment, so the call then finds it. */
    private static void awaitWaiting(ContainerHandle environment) {
        await().until(() -> environment.getState() == ContainerState.WARM);
    }

    @Test
    void callsFindAsManyEnvironmentsAsTheConfigurationSays() {
        start("orders=2");
        LambdaFunction orders = function("orders");
        ContainerHandle first = environment("first");
        ContainerHandle second = environment("second");
        ContainerHandle third = environment("third");
        when(launcher.launch(orders)).thenReturn(first, second, third);

        pool.deployed(orders, null);
        awaitWaiting(first);
        awaitWaiting(second);

        assertEquals(Set.of(first, second), Set.of(pool.acquire(orders), pool.acquire(orders)));
        verify(launcher, times(2)).launch(orders);
        assertSame(third, pool.acquire(orders));
    }

    // Catches: an environment started ahead of calls, which runs the function's init code, while the function's
    // environment key is refused; the first call then finds none and is refused itself.
    @Test
    void aFunctionWhoseEnvironmentKeyIsRefusedStartsNoEnvironmentAheadOfItsCalls() {
        start("orders");
        LambdaFunction orders = function("orders");
        when(keys.invocationRefusal(orders)).thenReturn(Optional.of(
                new AwsException("KMSDisabledException", "the key is disabled", 502)));

        pool.deployed(orders, null);

        verify(keys, timeout(5000)).invocationRefusal(orders);
        verify(launcher, after(200).never()).launch(any());
        assertThrows(EnvironmentKeyRefusedException.class, () -> pool.acquire(orders));
    }

    @Test
    void anotherFunctionAndAnotherQualifierStartNothing() {
        start("orders:live");
        LambdaFunction orders = function("orders");

        pool.deployed(orders, null);
        pool.deployed(orders, "7");
        pool.deployed(function("invoices"), "live");

        verify(launcher, after(200).never()).launch(any());
    }

    @Test
    void anEnvironmentThatFailsToInitializeIsStoppedAndStartedOnceMore() throws Exception {
        start("orders");
        LambdaFunction orders = function("orders");
        ContainerHandle broken = environmentThatFailsToInitialize("broken");
        ContainerHandle second = environment("second");
        when(launcher.launch(orders)).thenReturn(broken, second);

        pool.deployed(orders, null);

        awaitWaiting(second);
        verify(launcher).stop(broken);
        assertSame(second, pool.acquire(orders));
        verify(launcher, times(2)).launch(orders);
    }

    @Test
    void aSecondFailureLeavesTheCallToStartItsOwn() throws Exception {
        start("orders");
        LambdaFunction orders = function("orders");
        ContainerHandle broken = environmentThatFailsToInitialize("broken");
        ContainerHandle brokenAgain = environmentThatFailsToInitialize("broken-again");
        ContainerHandle own = environment("own");
        when(launcher.launch(orders)).thenReturn(broken, brokenAgain, own);

        pool.deployed(orders, null);

        verify(launcher, timeout(5000)).stop(brokenAgain);
        assertSame(own, pool.acquire(orders));
        verify(launcher, times(3)).launch(orders);
    }

    @Test
    void aStartThatFailsLeavesTheCallToStartItsOwn() {
        start("orders");
        LambdaFunction orders = function("orders");
        ContainerHandle own = environment("own");
        when(launcher.launch(orders)).thenThrow(new IllegalStateException("no such image")).thenReturn(own);

        pool.deployed(orders, null);

        verify(launcher, timeout(5000)).launch(orders);
        assertSame(own, pool.acquire(orders));
    }

    // Catches: environments that start in the order in which their functions were deployed, so that the function that
    // is called first is still cold when its call comes, because many others were deployed before it.
    @Test
    void environmentsThatWaitStartInTheOrderOfTheConfiguration() {
        start("checkout", "orders:live", "invoices", "reports-*=2");
        pool.initializingAhead = new RankedPlaces(1);
        List<String> started = new CopyOnWriteArrayList<>();
        CountDownLatch finish = new CountDownLatch(1);
        when(launcher.launch(any())).thenAnswer(call -> {
            String name = call.<LambdaFunction>getArgument(0).getFunctionName();
            started.add(name);
            RuntimeApiServer runtime = mock(RuntimeApiServer.class);
            if (name.equals("checkout")) {
                doAnswer(initialization -> {
                    finish.await();
                    return null;
                }).when(runtime).awaitInitialization(anyLong());
            }
            return new ContainerHandle(name + started.size(), name, runtime, ContainerState.COLD);
        });
        pool.deployed(function("checkout"), null);
        await().until(() -> !started.isEmpty());

        pool.deployed(function("reports-b"), null);
        pool.deployed(function("reports-a"), null);
        pool.deployed(function("invoices"), null);
        pool.deployed(function("orders"), "live");
        finish.countDown();

        await().until(() -> started.size() == 7);
        assertEquals(List.of("checkout", "orders", "invoices", "reports-b", "reports-b", "reports-a", "reports-a"),
                started);
    }

    @Test
    void anUpdateDuringTheInitializationStopsTheOldEnvironment() throws Exception {
        start("orders");
        LambdaFunction orders = function("orders");
        ContainerHandle old = environment("old");
        ContainerHandle updated = environment("updated");
        when(launcher.launch(orders)).thenReturn(old, updated);
        CountDownLatch initializing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(call -> {
            initializing.countDown();
            finish.await();
            return null;
        }).when(old.getRuntimeApiServer()).awaitInitialization(anyLong());
        pool.deployed(orders, null);
        initializing.await();

        pool.drainEnvironment(orders);
        finish.countDown();
        verify(launcher, timeout(5000)).stop(old);
        pool.deployed(orders, null);

        awaitWaiting(updated);
        assertSame(updated, pool.acquire(orders));
    }

    @Test
    void callsThatStartAnEnvironmentGoFirstAndADeletionMeanwhileStartsNothing() throws Exception {
        start("orders");
        LambdaFunction orders = function("orders");
        LambdaFunction called = function("called");
        CountDownLatch launching = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(launcher.launch(called)).thenAnswer(call -> {
            launching.countDown();
            finish.await();
            return environment("called");
        });
        Thread call = Thread.ofVirtual().start(() -> pool.acquire(called));
        launching.await();

        pool.deployed(orders, null);
        verify(launcher, after(200).never()).launch(orders);
        pool.drainFunction(orders);
        finish.countDown();
        call.join();

        verify(launcher, after(200).never()).launch(orders);
    }

    // Catches: a call five minutes after the last one, whose function has to start again.
    @Test
    void asManyAsTheConfigurationSaysStayWarmHoweverLongNoCallComes() {
        start("orders");
        LambdaFunction orders = function("orders");
        when(launcher.launch(orders)).thenReturn(environment("early"), environment("second"));
        pool.deployed(orders, null);
        await().until(() -> pool.awaitsFirstCall("orders"));

        clock.advance(IDLE_TIMEOUT.multipliedBy(10));
        pool.evictIdleContainers();
        verify(launcher, never()).stop(any());

        ContainerHandle one = pool.acquire(orders);
        ContainerHandle other = pool.acquire(orders);
        pool.release(one);
        pool.release(other);
        clock.advance(IDLE_TIMEOUT.multipliedBy(10));
        pool.evictIdleContainers();
        verify(launcher, times(1)).stop(any());
        pool.acquire(orders);
        verify(launcher, times(2)).launch(orders);
    }

    // Catches: a version that stays warm for good although the alias that calls named is gone.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nothingStaysWarmForAnAliasOrAFunctionThatIsDeleted(boolean wholeFunction) {
        start("orders:live");
        LambdaFunction orders = function("orders");
        ContainerHandle environment = environment("one");
        when(launcher.launch(orders)).thenReturn(environment);
        pool.deployed(orders, "live");
        awaitWaiting(environment);
        clock.advance(IDLE_TIMEOUT.multipliedBy(10));
        pool.evictIdleContainers();
        verify(launcher, never()).stop(any());

        if (wholeFunction) {
            pool.deleteFunction(orders);
        } else {
            pool.deleteQualifier(orders, "live");
        }

        pool.evictIdleContainers();
        verify(launcher).stop(environment);
    }

    @Test
    void anAliasThatMovesKeepsNothingWarmOfTheVersionBefore() {
        start("orders:live");
        LambdaFunction before = version(1);
        LambdaFunction after = version(2);
        ContainerHandle first = environment("first");
        ContainerHandle second = environment("second");
        when(launcher.launch(before)).thenReturn(first);
        when(launcher.launch(after)).thenReturn(second);
        pool.deployed(before, "live");
        awaitWaiting(first);
        pool.deployed(after, "live");
        awaitWaiting(second);

        clock.advance(IDLE_TIMEOUT);
        pool.evictIdleContainers();

        verify(launcher).stop(first);
        verify(launcher, never()).stop(second);
    }

    private static LambdaFunction version(int number) {
        LambdaFunction version = function("orders");
        version.setFunctionArn(version.getFunctionArn() + ":" + number);
        return version;
    }

    @Test
    void anEnvironmentThatIsReadyWhileACallWaitsForItsOwnServesThatCall() throws Exception {
        start("orders");
        LambdaFunction orders = function("orders");
        ContainerHandle ahead = environment("ahead");
        ContainerHandle own = environment("own");
        when(launcher.launch(orders)).thenReturn(ahead, own);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(call -> {
            finish.await();
            return null;
        }).when(ahead.getRuntimeApiServer()).awaitInitialization(anyLong());
        pool.deployed(orders, null);
        verify(launcher, timeout(5000)).launch(orders);
        assertSame(own, pool.acquire(orders));

        finish.countDown();

        assertSame(ahead, pool.freedBefore(own).get(5, TimeUnit.SECONDS));
        pool.leaveOwn(orders, own);
        pool.release(ahead);
        assertFalse(pool.awaitsFirstCall("orders"));
    }

    @Test
    void theOverallLimitStopsUsedEnvironmentsFirst() {
        start(2, "orders");
        LambdaFunction orders = function("orders");
        LambdaFunction called = function("called");
        ContainerHandle waiting = environment("waiting");
        ContainerHandle used = environment("used");
        ContainerHandle usedLater = environment("used-later");
        when(launcher.launch(orders)).thenReturn(waiting);
        when(launcher.launch(called)).thenReturn(used, usedLater);
        ContainerHandle first = pool.acquire(called);
        ContainerHandle second = pool.acquire(called);
        pool.deployed(orders, null);
        awaitWaiting(waiting);

        pool.release(first);
        pool.release(second);

        verify(launcher).stop(used);
        assertSame(waiting, pool.acquire(orders));
        assertSame(usedLater, pool.acquire(called));
    }

    // Catches: a function that starts cold at each of its calls, because its environment is the only one that is not
    // waiting for a first call.
    @Test
    void theEnvironmentThatWasUsedLastStaysWhenAllOthersWaitForTheirFirstCall() {
        start(4, "orders=4");
        LambdaFunction orders = function("orders");
        LambdaFunction called = function("called");
        List<ContainerHandle> waiting = List.of(environment("a"), environment("b"), environment("c"), environment("d"));
        ContainerHandle used = environment("used");
        when(launcher.launch(orders)).thenReturn(waiting.get(0), waiting.get(1), waiting.get(2), waiting.get(3));
        when(launcher.launch(called)).thenReturn(used);
        pool.deployed(orders, null);
        waiting.forEach(PreInitializedEnvironmentsTest::awaitWaiting);
        clock.advance(Duration.ofMillis(1));

        pool.release(pool.acquire(called));

        verify(launcher, timeout(5000)).stop(argThat(waiting::contains));
        verify(launcher, after(200).never()).stop(used);
        assertSame(used, pool.acquire(called));
        verify(launcher, times(1)).launch(called);
    }

    // Catches: an environment that no call waits for and that does not start for want of a port or of Docker budget,
    // while an idle one is over the overall limit; or one that costs another function an environment within it.
    @ParameterizedTest
    @CsvSource({"5,true", "5,false", "4,true"})
    void aFullLimitTakesAnIdleEnvironmentFromOverTheOverallLimitAlone(int idle, boolean noPort) throws Exception {
        start(4, "orders");
        LaunchActivity busy = new LaunchActivity();
        pool.starts = busy;
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> busy.track(() -> {
            begun.countDown();
            return assertDoesNotThrow(() -> end.await(20, TimeUnit.SECONDS));
        }));
        assertTrue(begun.await(5, TimeUnit.SECONDS));
        for (int i = 1; i <= idle; i++) {
            LambdaFunction called = function("called-" + i);
            ContainerHandle environment = environment("called-" + i);
            when(launcher.launch(called)).thenReturn(environment);
            pool.release(pool.acquire(called));
            clock.advance(Duration.ofMillis(1));
        }
        LambdaFunction orders = function("orders");
        ContainerHandle ahead = environment("ahead");
        when(launcher.launch(orders)).thenThrow(noPort ? new RuntimeApiPortsExhaustedException("no free ports")
                : new DockerCapacityExceededException("lambda", idle)).thenReturn(ahead);

        pool.deployed(orders, null);

        if (idle > 4) {
            awaitWaiting(ahead);
            verify(launcher).stop(argThat(environment -> environment.getContainerId().equals("called-1")));
        } else {
            verify(launcher, timeout(5000)).launch(orders);
            verify(launcher, after(200).never()).stop(any());
            verify(launcher, times(1)).launch(orders);
        }
        end.countDown();
    }
}
