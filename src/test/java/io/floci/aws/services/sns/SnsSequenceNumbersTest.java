package io.floci.aws.services.sns;

import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnsSequenceNumbersTest {

    private final TestTime time = TestTime.create();
    private final SnsSequenceNumbers numbers = new SnsSequenceNumbers(time.clock());

    @Test
    void theyRiseWithinAMillisecondAndWithTheClock() {
        List<String> given = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            given.add(numbers.next());
        }
        time.advance(Duration.ofSeconds(1));
        given.add(numbers.next());

        given.forEach(number -> assertTrue(number.matches("1\\d{19}"), number));
        assertEquals(given, List.copyOf(new TreeSet<>(given)));
    }

    @Test
    void theyGoOnRisingAfterARestart() {
        String before = numbers.next();
        time.advance(Duration.ofSeconds(1));

        String after = new SnsSequenceNumbers(time.clock()).next();

        assertTrue(before.compareTo(after) < 0, before + " " + after);
    }
}
