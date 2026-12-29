package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What holds for the filters of every describe call, whatever their names. A test of such calls names them. */
interface Ec2FilterContract {

    // A value that nothing has for any filter.
    String NO_SUCH_VALUE = "floci-no-such-value";

    /** The filter names a call takes, what it finds for a name and its values, and names of other calls it refuses. */
    record FilteredCall(Collection<String> names, BiFunction<String, String[], Set<String>> found, String... refused) {}

    /** The calls, once there is something for them to find. */
    List<FilteredCall> filteredCalls() throws Exception;

    static Set<String> withTag(Set<String> names) {
        Set<String> all = new TreeSet<>(names);
        all.add("tag:Name");
        return all;
    }

    @Test
    default void aFilterFindsNothingForAValueNothingHas() throws Exception {
        assertNoFilterFinds(NO_SUCH_VALUE);
    }

    @Test
    default void aFilterWithoutValuesFindsNothing() throws Exception {
        assertNoFilterFinds();
    }

    @Test
    default void aFilterNameTheCallDoesNotTakeIsRefused() throws Exception {
        for (FilteredCall call : filteredCalls()) {
            for (String name : Stream.concat(Stream.of("not-a-filter"), Stream.of(call.refused())).toList()) {
                AwsException refused = assertThrows(AwsException.class,
                        () -> call.found().apply(name, new String[]{"anything"}), name);

                assertEquals("InvalidParameterValue", refused.getErrorCode(), name);
                assertEquals(400, refused.getHttpStatus(), name);
                assertTrue(refused.getMessage().contains(name), refused.getMessage());
            }
        }
    }

    private void assertNoFilterFinds(String... values) throws Exception {
        for (FilteredCall call : filteredCalls()) {
            assertFalse(finding(call, "*").isEmpty(), "nothing is there to find for " + call.names());
            assertEquals(List.of(), finding(call, values));
        }
    }

    /** The names of the call's filters that find something for {@code values}. */
    private static List<String> finding(FilteredCall call, String... values) {
        return call.names().stream().filter(name -> !call.found().apply(name, values).isEmpty()).toList();
    }
}
