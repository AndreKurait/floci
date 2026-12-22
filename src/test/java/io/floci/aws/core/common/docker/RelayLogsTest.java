package io.floci.aws.core.common.docker;

import io.floci.aws.core.common.RepeatedWarnings;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class RelayLogsTest {

    private static final String REFUSED =
            "2026/01/01 00:00:00 socat[8] E connect(5, AF=2 10.0.0.1:4566, 16): Connection refused";

    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private final ContainerLogStreamer streamer = mock(ContainerLogStreamer.class);
    private final RelayLogs logs = new RelayLogs(streamer, new RepeatedWarnings<>(now::get));

    @Test
    void aFailedBackendConnectIsAWarningAndConnectionNoticesAreNot() {
        List<String> warnings = warningsOf(() -> {
            logs.log("vpc-aws-api", "2026/01/01 00:00:00 socat[7] N accepting connection from AF=2 10.0.0.2:5000");
            logs.log("vpc-aws-api", REFUSED);
        });

        assertEquals(List.of("[relay:vpc-aws-api] " + REFUSED), warnings);
    }

    // Catches: a client reconnecting in a loop setting the rate Floci's log grows at.
    @Test
    void aBurstOfFailedConnectionsWarnsOncePerRelayAndTheNextWarningCountsTheRest() {
        List<String> burst = warningsOf(() -> {
            for (int connection = 0; connection < 500; connection++) {
                logs.log("vpc-aws-api", REFUSED);
            }
            logs.log("ecs-credentials", REFUSED);
        });
        assertEquals(List.of("[relay:vpc-aws-api] " + REFUSED, "[relay:ecs-credentials] " + REFUSED), burst);

        now.addAndGet(RepeatedWarnings.WINDOW.toNanos());
        assertEquals(List.of("[relay:vpc-aws-api] " + REFUSED + " (and 499 more since the previous warning)"),
                warningsOf(() -> logs.log("vpc-aws-api", REFUSED)));
    }

    @Test
    void aLineIsLoggedAsOneLine() {
        List<String> warnings = warningsOf(() -> logs.log("vpc-aws-api", "socat[8] E bad\rpeer\u001b[31m\u2028name"));

        assertEquals(List.of("[relay:vpc-aws-api] socat[8] E badpeer[31mname"), warnings);
    }

    // Catches: a Docker connection held for the whole life of every relay container.
    @Test
    @SuppressWarnings("unchecked")
    void aRelaysLogIsReadOnATimer() {
        logs.follow("container-1", "vpc-aws-api");

        ArgumentCaptor<Consumer<String>> observer = ArgumentCaptor.forClass(Consumer.class);
        verify(streamer).observePolled(eq("container-1"), observer.capture());
        verifyNoMoreInteractions(streamer);
        List<String> warnings = warningsOf(() -> observer.getValue().accept(REFUSED));
        assertTrue(warnings.getFirst().contains("vpc-aws-api"), warnings.toString());
    }

    private static List<String> warningsOf(Runnable action) {
        return LogCapture.warnings(LogCapture.captureFromThisThread(RelayLogs.class, action));
    }
}
