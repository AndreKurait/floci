package io.floci.aws.services.lambda.runtime;

import io.floci.aws.core.common.docker.ConnectionAdmission.Verdict;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A runtime refused for where it connects from is named in the log, since it shows only an end of stream. */
class RuntimeApiPeersRefusalLogTest {

    private static InetAddress address(String literal) throws Exception {
        return InetAddress.getByName(literal);
    }

    @Test
    void theFirstConnectionRefusedFromAnAddressOutsideThePinIsNamedWithThePinnedAddresses() throws Exception {
        RuntimeApiPeers peers = new RuntimeApiPeers();
        peers.pin(List.of("172.18.0.5"));

        List<LogRecord> records = LogCapture.captureFromThisThread(RuntimeApiPeers.class, () -> {
            try {
                assertEquals(Verdict.REFUSE, peers.verdict(address("172.18.0.1"), address("10.0.3.7")));
                assertEquals(Verdict.REFUSE, peers.verdict(address("172.18.0.1"), address("10.0.3.7")));
                assertEquals(Verdict.ADMIT, peers.verdict(address("172.18.0.1"), address("172.18.0.5")));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });

        assertEquals(1, records.size(), "a runtime that retries is named once: " + records);
        assertEquals(Level.WARNING, records.get(0).getLevel());
        String message = records.get(0).getMessage() + Arrays.toString(records.get(0).getParameters());
        assertTrue(message.contains("10.0.3.7") && message.contains("172.18.0.5"), message);
    }

    @Test
    void anotherRefusedAddressIsNamedToo() throws Exception {
        RuntimeApiPeers peers = new RuntimeApiPeers();
        peers.pin(List.of("172.18.0.5"));

        List<LogRecord> records = LogCapture.captureFromThisThread(RuntimeApiPeers.class, () -> {
            try {
                peers.verdict(address("172.18.0.1"), address("10.0.3.7"));
                peers.verdict(address("172.18.0.1"), address("10.0.3.8"));
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });

        assertEquals(2, records.size());
    }

    @Test
    void aServerPinnedToLoopbackAloneSaysSoOnce() {
        RuntimeApiPeers peers = new RuntimeApiPeers();

        List<LogRecord> records = LogCapture.captureFromThisThread(RuntimeApiPeers.class, peers::pinLoopbackOnly);

        assertEquals(1, records.size(), records.toString());
        assertEquals(Level.WARNING, records.get(0).getLevel());
        assertTrue(records.get(0).getMessage().contains("loopback alone"), records.get(0).getMessage());
    }

    @Test
    void aPinOfTheEnvironmentsOwnAddressesLogsNothing() {
        RuntimeApiPeers peers = new RuntimeApiPeers();

        List<LogRecord> records = LogCapture.captureFromThisThread(RuntimeApiPeers.class,
                () -> peers.pin(List.of("172.18.0.5")));

        assertEquals(List.of(), records);
    }
}
