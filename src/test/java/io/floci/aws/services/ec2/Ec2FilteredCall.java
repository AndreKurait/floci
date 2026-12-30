package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A describe call: the filter names it takes, what it answers for a list of filters, the id of a resource, and names of
 * other calls it refuses.
 */
record Ec2FilteredCall<T>(Set<String> names, Function<List<Map.Entry<String, List<String>>>, List<T>> described,
                          Function<T, String> id, String... refused) {

    /** One filter of the call, for a table of its values and what each of them finds. */
    record Filter<T>(Ec2FilteredCall<T> call, String name) {

        /** Asserts that each of {@code values}, given alone, finds {@code expected} and nothing else. */
        Filter<T> finds(T expected, String... values) {
            return finds(List.of(expected), values);
        }

        Filter<T> finds(List<T> expected, String... values) {
            assertNotEquals(0, values.length, name);
            for (String value : values) {
                call.assertFinds(expected, name + "=" + value);
            }
            return this;
        }

        Filter<T> findsNothing(String... values) {
            return finds(List.of(), values);
        }
    }

    Filter<T> filter(String name) {
        return new Filter<>(this, name);
    }

    /** Asserts what the call finds for {@code filters} together, each written as {@link #filters} reads it. */
    void assertFinds(List<T> expected, String... filters) {
        assertEquals(ids(expected), ids(described.apply(filters(filters))), () -> String.join(" and ", filters));
    }

    /** Asserts that the call takes none of {@code others} as the name of a filter. */
    void assertRefuses(String... others) {
        for (String name : others) {
            AwsException refused = assertThrows(AwsException.class, () -> found(name, "anything"), name);

            assertEquals("InvalidParameterValue", refused.getErrorCode(), name);
            assertEquals(400, refused.getHttpStatus(), name);
            assertTrue(refused.getMessage().contains(name), refused.getMessage());
        }
    }

    /** The ids of what the call finds for one filter with {@code values}, any of which may match, or with none. */
    List<String> found(String name, String... values) {
        return ids(described.apply(List.of(Map.entry(name, List.of(values)))));
    }

    /** The names of the call's filters that find something for {@code values}. */
    List<String> namesFinding(String... values) {
        return names.stream().filter(name -> !found(name, values).isEmpty()).toList();
    }

    /** The filters of a request, each written {@code name=value}. A name written twice has both values. */
    static List<Map.Entry<String, List<String>>> filters(String... namesAndValues) {
        Map<String, List<String>> filters = new LinkedHashMap<>();
        for (String filter : namesAndValues) {
            String[] parts = filter.split("=", 2);
            filters.computeIfAbsent(parts[0], name -> new ArrayList<>()).add(parts[1]);
        }
        return List.copyOf(filters.entrySet());
    }

    /** {@code filters} behind one more, which leaves out what the test did not make. */
    static List<Map.Entry<String, List<String>>> within(List<Map.Entry<String, List<String>>> filters, String name,
                                                        String... values) {
        List<Map.Entry<String, List<String>>> all = new ArrayList<>(List.of(Map.entry(name, List.of(values))));
        all.addAll(filters);
        return all;
    }

    private List<String> ids(List<T> resources) {
        return resources.stream().map(id).sorted().toList();
    }
}
