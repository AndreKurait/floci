package io.floci.aws.services.rds.container;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresDumpTextTest {

    /** With a replacement character of its own, which stays one. */
    @ParameterizedTest
    @ValueSource(strings = {"", "SELECT 1;\n", "-- Gr\u00FC\u00DFe \uD83D\uDE00\n", "-- a \uFFFD in the data\n"})
    void aDumpInUtf8IsStoredAsItIs(String dump) {
        byte[] bytes = dump.getBytes(StandardCharsets.UTF_8);

        assertEquals(dump, PostgresDumpText.of(bytes));
        assertArrayEquals(bytes, PostgresDumpText.bytes(dump));
    }

    /** One byte each, then characters cut off after two and three bytes, and one of the text's own between them. */
    @ParameterizedTest
    @ValueSource(strings = {"81", "4772fcdf650a", "e282", "f09f98", "41e282efbfbd810af09f9842", "8e8e", "c3a9e9c3a9"})
    void aDumpWithOtherBytesComesBackAsItWas(String hex) {
        assertComesBack(HexFormat.of().parseHex(hex));
    }

    @Test
    void anyBytesComeBackAsTheyWere() {
        Random random = new Random(1);
        for (int i = 0; i < 2000; i++) {
            byte[] dump = new byte[random.nextInt(1, 60)];
            random.nextBytes(dump);
            // Never part of a UTF-8 character.
            dump[random.nextInt(dump.length)] = (byte) 0xFF;
            assertComesBack(dump);
        }
    }

    private static void assertComesBack(byte[] dump) {
        String stored = PostgresDumpText.of(dump);

        assertArrayEquals(dump, PostgresDumpText.bytes(stored), stored);
        assertTrue(stored.startsWith("-- Floci: "), stored);
        assertEquals(new String(dump, StandardCharsets.UTF_8), stored.substring(stored.indexOf('\n') + 1),
                "a restore that does not know the first line reads the dump as UTF-8");
    }
}
