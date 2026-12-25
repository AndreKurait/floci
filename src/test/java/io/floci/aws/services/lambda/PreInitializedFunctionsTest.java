package io.floci.aws.services.lambda;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreInitializedFunctionsTest {

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "create-order, -, 1",
        "create-orders, -, 0",
        "resize-image, -, 3",
        "resize-, -, 3",
        "nightly-report-eu, -, 2",
        "checkout, -, 0",
        "checkout, live, 1",
        "checkout, 7, 0",
        "refund, 7, 4",
        "refund, live, 4",
        "refund, -, 0",
        "create-order, live, 0",
        "resize-image, live, 0",
        "a.b, -, 1",
        "a-b, -, 0"
    })
    void theFirstEntryThatMatchesTheNameOfTheCallSaysHowMany(String function, String qualifier, int environments) {
        PreInitializedFunctions functions = PreInitializedFunctions.of(List.of("create-order", " resize-* = 3 ",
                "nightly-*-eu=2", "nightly-*=9", "checkout:live", "refund:*=4", "a.b", ""));

        assertEquals(environments, functions.environments(function, qualifier));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "create-order, -, 0",
        "nightly-report-eu, -, 2",
        "nightly-report-us, -, 3",
        "refund, live, 4",
        "refund, -, -1"
    })
    void theFirstEntryThatMatchesSaysThePosition(String function, String qualifier, int position) {
        PreInitializedFunctions functions = PreInitializedFunctions.of(List.of("create-order", " resize-* = 3 ",
                "nightly-*-eu=2", "nightly-*=9", "", "refund:*=4"));

        assertEquals(position, functions.position(function, qualifier));
    }

    @Test
    void namesNothingByDefault() {
        assertEquals(0, PreInitializedFunctions.NONE.environments("create-order", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"create-order=0", "create-order=-1", "create-order=two", "create-order=", "=2"})
    void refusesAnEntryItCannotRead(String entry) {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> PreInitializedFunctions.of(List.of(entry)));

        assertTrue(refused.getMessage().contains("floci.services.lambda.pre-initialized-functions"), refused.getMessage());
        assertTrue(refused.getMessage().endsWith(entry), refused.getMessage());
    }
}
