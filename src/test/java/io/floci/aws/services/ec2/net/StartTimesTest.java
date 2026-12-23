package io.floci.aws.services.ec2.net;

import io.floci.aws.services.ec2.net.StartTimes.Step;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StartTimesTest {
    @Test
    void whatRunsSideBySideCountsOnceAndDockerIsTheRest() {
        StartTimes times = new StartTimes();
        times.during(() -> {
            spend(Step.WAITING, 500);
            List<StartTimes> members = new ArrayList<>();
            List<Supplier<Object>> zones = List.of(
                    StartTimes.beside(members, () -> spend(Step.WAITING, 2000)),
                    StartTimes.beside(members, () -> spend(Step.WAITING, 1500)));
            zones.forEach(Supplier::get);
            StartTimes.longest(members);
            spend(Step.ROUTES, 1250);
            return spend(Step.POLICIES, 3000);
        });

        assertEquals("8.0 s: Docker 1.2 s, waiting 2.5 s, policies 3.0 s, routes 1.3 s",
                times.summary(TimeUnit.MILLISECONDS.toNanos(7951)));
    }

    @Test
    void aStartIsLoggedOnceWithItsOwnerAndTheTimeItWaitedForItsTurn() {
        List<String> lines = LogCapture.formattedFromThisThread(StartTimes.class, () -> {
            assertEquals("started", StartTimes.logged("vpce-1", 3, TimeUnit.SECONDS.toNanos(7), () -> "started"));
            spend(Step.ROUTES, 1000);
        });

        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().matches("Started 3 network interfaces of vpce-1 in \\d+\\.\\d s: Docker \\d+\\.\\d s,"
                + " waiting 7\\.0 s, policies 0\\.0 s, routes 0\\.0 s"), lines.getFirst());
    }

    @Test
    void aFailedStartIsNotLoggedAsStarted() {
        assertEquals(List.of(), LogCapture.formattedFromThisThread(StartTimes.class, () ->
                assertThrows(IllegalStateException.class, () -> StartTimes.logged("vpce-1", 3, 0, () -> {
                    throw new IllegalStateException("no namespace");
                }))));
    }

    private static Object spend(Step step, long millis) {
        StartTimes.spent(step, TimeUnit.MILLISECONDS.toNanos(millis));
        return null;
    }
}
