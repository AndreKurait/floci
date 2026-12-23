package io.floci.aws.services.aps;

import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CortexLogLinesTest {

    @Test
    void aHandedSecretPrintsMaskedHoweverTheLineQuotesIt() {
        String log = String.join("\n",
                "level=error msg=\"notify failed\" config=\"secret_key: SECRETBARE01\"",
                "{\"level\":\"warn\",\"cfg\":\"sigv4:\\n  secret_key: \\\"SECRETJSON02\\\"\"}",
                "level=warn secret_key: 'SECRETQUOTED03' rest");

        String shown = CortexLogLines.shown(log);

        assertFalse(shown.contains("SECRETBARE01"), shown);
        assertFalse(shown.contains("SECRETJSON02"), shown);
        assertFalse(shown.contains("SECRETQUOTED03"), shown);
        assertEquals(3, shown.lines().filter(line -> line.contains("secret_key: ")).count(), shown);
        assertTrue(shown.contains("secret_key: ***"), shown);
        assertTrue(shown.contains("rest"), shown);
    }

    @Test
    void theLastWarningsAreShownOrElseTheLastLines() {
        String quiet = IntStream.range(0, 70).mapToObj(i -> "level=info line " + i)
                .collect(Collectors.joining("\n"));
        String shownQuiet = CortexLogLines.shown(quiet);
        assertEquals(CortexLogLines.SHOWN, shownQuiet.lines().count());
        assertTrue(shownQuiet.endsWith("line 69"), shownQuiet);

        String noisy = "level=info before\nlevel=error dial tcp: lookup host.docker.internal\nlevel=info after";
        assertEquals("level=error dial tcp: lookup host.docker.internal", CortexLogLines.shown(noisy));
    }
}
