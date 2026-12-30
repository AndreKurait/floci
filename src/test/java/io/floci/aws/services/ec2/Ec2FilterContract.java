package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * What holds for the filters of every describe call, whatever their names. A test of such calls makes them with
 * {@link #call} and creates something for each of them to find before each test.
 */
abstract class Ec2FilterContract {

    // A value that nothing has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final List<Ec2FilteredCall<?>> calls = new ArrayList<>();

    <T> Ec2FilteredCall<T> call(Set<String> names, Function<List<Map.Entry<String, List<String>>>, List<T>> described,
                                Function<T, String> id, String... refused) {
        Ec2FilteredCall<T> call = new Ec2FilteredCall<>(names, described, id, refused);
        calls.add(call);
        return call;
    }

    static Set<String> withTag(Set<String> names) {
        Set<String> all = new TreeSet<>(names);
        all.add("tag:Name");
        return all;
    }

    @Test
    void aFilterFindsNothingForAValueNothingHas() {
        assertNoFilterFinds(NO_SUCH_VALUE);
    }

    @Test
    void aFilterWithoutValuesFindsNothing() {
        assertNoFilterFinds();
    }

    @Test
    void aFilterNameTheCallDoesNotTakeIsRefused() {
        assertFalse(calls.isEmpty());
        for (Ec2FilteredCall<?> call : calls) {
            call.assertRefuses("not-a-filter");
            call.assertRefuses(call.refused());
        }
    }

    private void assertNoFilterFinds(String... values) {
        assertFalse(calls.isEmpty());
        for (Ec2FilteredCall<?> call : calls) {
            assertFalse(call.namesFinding("*").isEmpty(), "nothing is there to find for " + call.names());
            assertEquals(List.of(), call.namesFinding(values));
        }
    }
}
