package io.floci.aws.core.common.docker;

import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RelayLogsTest {

    @Test
    void aFailedBackendConnectIsAWarningAndConnectionNoticesAreNot() {
        List<String> warnings = LogCapture.warnings(LogCapture.capture(RelayLogs.class, () -> {
            RelayLogs.log("vpc-aws-api", "2026/01/01 00:00:00 socat[7] N accepting connection from AF=2 10.0.0.2:5000");
            RelayLogs.log("vpc-aws-api",
                    "2026/01/01 00:00:00 socat[8] E connect(5, AF=2 10.0.0.1:4566, 16): Connection refused");
        }));

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("vpc-aws-api") && warnings.getFirst().contains("Connection refused"));
    }
}
